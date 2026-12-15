package com.alibaba.cloud.ai.durable;

import org.springframework.context.SmartLifecycle;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

final class DurableLifecycle implements SmartLifecycle {
    private record Binding(String id, String version, String harness, String stateVersion) {}
    private record Poller(WorkerHost host, Thread thread) {}

    private final AgentClient client;
    private final List<? extends HarnessAdapter> adapters;
    private final List<Poller> polling = new ArrayList<>();

    DurableLifecycle(AgentClient client, List<? extends HarnessAdapter> adapters) {
        this.client = client;
        this.adapters = List.copyOf(adapters);
        var keys = new HashSet<Binding>();
        for (var adapter : adapters)
            if (!keys.add(binding(adapter)))
                throw new IllegalArgumentException("Duplicate Durable Agent binding");
    }

    private static Binding binding(HarnessAdapter adapter) {
        return adapter instanceof DurableAgent<?> agent
                ? new Binding(agent.id(), agent.version(), agent.harness(), agent.stateVersion())
                : new Binding("spring-ai", "", "spring-ai", "1");
    }

    @Override
    public synchronized void start() {
        if (isRunning()) return;
        stop();
        for (var adapter : adapters) {
            var key = binding(adapter);
            var host = new WorkerHost(client, adapter);
            var thread = new Thread(() -> {
                try (host) {
                    host.run(key.harness(), key.stateVersion());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException e) {
                    throw new IllegalStateException("Durable worker failed for " + key.id(), e);
                }
            }, "saa-" + key.id() + "-" + key.version());
            polling.add(new Poller(host, thread));
            thread.start();
        }
    }

    @Override
    public synchronized void stop() {
        for (var poller : polling) {
            poller.thread().interrupt();
            poller.host().close();
        }
        polling.clear();
    }

    @Override
    public synchronized boolean isRunning() {
        return !polling.isEmpty() && polling.stream().allMatch(p -> p.thread().isAlive());
    }
}
