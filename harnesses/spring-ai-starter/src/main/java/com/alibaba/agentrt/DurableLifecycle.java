package com.alibaba.agentrt;

import org.springframework.context.SmartLifecycle;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

final class DurableLifecycle implements SmartLifecycle {
    private record Binding(String id, String version, String harness, String stateVersion) {}

    private final AgentClient client;
    private final List<? extends HarnessAdapter> adapters;
    private final List<WorkerHost> polling = new ArrayList<>();

    DurableLifecycle(AgentClient client, List<? extends HarnessAdapter> adapters) {
        this.client = client;
        this.adapters = List.copyOf(adapters);
        var keys = new HashSet<Binding>();
        for (var adapter : adapters)
            if (!keys.add(binding(adapter)))
                throw new IllegalArgumentException("Duplicate Durable Agent binding");
    }

    private static Binding binding(HarnessAdapter adapter) {
        if (adapter instanceof FrameworkBinding binding)
            return new Binding(binding.id(), binding.version(), binding.harness(), binding.stateVersion());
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
            polling.add(new WorkerHost(client, adapter).start(key.harness(), key.stateVersion()));
        }
    }

    @Override
    public synchronized void stop() {
        polling.forEach(WorkerHost::close);
        polling.clear();
    }

    @Override
    public synchronized boolean isRunning() {
        return !polling.isEmpty() && polling.stream().allMatch(WorkerHost::isRunning);
    }
}
