package com.alibaba.agentrt;

import static com.alibaba.agentrt.Wire.*;

import com.alibaba.agentrt.AgentClient.ApiException;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public final class WorkerHost implements AutoCloseable {
    private final AgentClient client;
    private volatile Thread polling;
    private final HarnessAdapter adapter;
    private final ScheduledExecutorService heartbeats =
            Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService inference = Executors.newSingleThreadExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();

    public WorkerHost(AgentClient client, HarnessAdapter adapter) {
        this.client = client;
        this.adapter = adapter;
    }

    /** An embedded Worker follows application lifetime and never launches a second JVM. */
    public synchronized WorkerHost start(String harness, String stateVersion) {
        if (closed.get() || polling != null) throw new IllegalStateException("Worker already started or closed");
        claimRequest(harness, stateVersion);
        polling = new Thread(() -> {
            try {
                run(harness, stateVersion);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                throw new IllegalStateException("Worker stopped for " + harness, e);
            } finally {
                close();
            }
        }, "agentrt-" + harness + "-worker");
        polling.start();
        return this;
    }

    public boolean isRunning() {
        return !closed.get() && polling != null && polling.isAlive();
    }

    private ObjectNode lease(ObjectNode w) {
        var fields = object();
        for (String key : List.of("sessionId", "turnId", "threadId", "epoch", "runId", "revision"))
            fields.set(key, w.required(key));
        return fields;
    }

    ObjectNode claimRequest(String harness, String stateVersion) {
        var claim =
                object().put("harness", harness)
                        .put("stateVersion", stateVersion)
                        .put("waitMs", 10000);
        if (adapter instanceof DurableAgent<?> agent) {
            if (!agent.harness().equals(harness) || !agent.stateVersion().equals(stateVersion))
                throw new IllegalArgumentException("Worker binding does not match the agent definition");
            claim.put("agentId", agent.id()).put("definitionVersion", agent.version());
        }
        if (adapter instanceof FrameworkBinding binding) {
            if (!binding.harness().equals(harness) || !binding.stateVersion().equals(stateVersion))
                throw new IllegalArgumentException("Worker binding does not match the framework");
            claim.put("agentId", binding.id()).put("definitionVersion", binding.version());
        }
        return claim;
    }

    public void run(String harness, String stateVersion) throws IOException, InterruptedException {
        long ttl = 0;
        var claim = claimRequest(harness, stateVersion);
        while (!closed.get() && !Thread.currentThread().isInterrupted()) {
            try {
                if (ttl == 0)
                    ttl =
                            client.invoke("worker/capabilities", object())
                                    .required("leaseMs")
                                    .asLong();
                var response = client.invoke("worker/claim", claim);
                if (response.get("work") instanceof ObjectNode work) process(work, ttl);
            } catch (ApiException exception) {
                if (exception.status == 401 || exception.status == 403) throw exception;
                System.err.println("Worker RPC: " + exception.code);
                Thread.sleep(250);
            } catch (IOException exception) {
                System.err.println("Runtime connection interrupted");
                Thread.sleep(500);
            }
        }
    }

    private void process(ObjectNode initial, long ttl) throws IOException, InterruptedException {
        var lost = new AtomicBoolean();
        var active = new AtomicReference<FutureTask<ObjectNode>>();
        var initialLease = lease(initial);
        var heartbeat =
                heartbeats.scheduleWithFixedDelay(
                        () -> {
                            try {
                                if (client.invoke("worker/renew", initialLease)
                                        .path("stop")
                                        .asBoolean()) lost.set(true);
                            } catch (Exception ex) {
                                lost.set(true);
                            }
                            var pending = active.get();
                            if (lost.get() && pending != null) pending.cancel(true);
                        },
                        ttl / 3,
                        ttl / 3,
                        TimeUnit.MILLISECONDS);
        try {
            var work = initial;
            while (work != null && !closed.get() && !lost.get()) {
                var current = lease(work);
                ObjectNode change;
                try {
                    if ("ready".equals(work.path("phase").asText())
                            && work.at("/definition/metadata/knowledge").isArray()) {
                        var context =
                                client.invoke(
                                        "worker/context",
                                        current.deepCopy().put("kind", "knowledge"));
                        work.set("documents", context.required("documents"));
                    }
                    Consumer<String> preview = chunk -> {
                        if (lost.get() || closed.get()) return;
                        try {
                            client.invoke("worker/preview", current.deepCopy().put("text", chunk));
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                        } catch (IOException ignored) {
                            // Previews are advisory.
                        }
                    };
                    var step = work;
                    String phase = step.required("phase").asText();
                    if ("model".equals(phase)) {
                        // Interrupt the provider on cancellation or loss of the lease. The polling
                        // thread survives cancellation, and cannot commit a late model response.
                        var task = new FutureTask<>(() -> adapter.step(step, preview));
                        active.set(task);
                        try {
                            if (lost.get() || closed.get()) return;
                            inference.execute(task);
                            change = task.get();
                        } catch (CancellationException ex) {
                            return;
                        } catch (ExecutionException ex) {
                            if (ex.getCause() instanceof Exception cause) throw cause;
                            throw ex;
                        } finally {
                            active.set(null);
                            task.cancel(true);
                        }
                    } else {
                        change = "decide".equals(phase) ? object().put("kind", "decision")
                                : adapter.step(step, preview);
                    }
                } catch (InterruptedException ex) {
                    throw ex;
                } catch (Exception error) {
                    System.err.println(
                            "Adapter: "
                                    + error.getClass().getSimpleName()
                                    + " at "
                                    + error.getStackTrace()[0]);
                    change = "ready".equals(work.path("phase").asText())
                            && work.at("/definition/metadata/knowledge").isArray() && !work.has("documents")
                            ? object().put("kind", "suspend")
                            : object().put("kind", "fail")
                                    .put("reason", "Harness step failed")
                                    .put("retry", true);
                }
                if (lost.get() || closed.get()) return;
                if ("model".equals(work.path("phase").asText())
                        && "decision".equals(change.path("kind").asText())) {
                    change.put("kind", "response");
                }
                if (work.has("operation")) change.set("operation", work.get("operation"));
                if ("prepare".equals(change.path("kind").asText()) && work.has("documents"))
                    change.set("materials", work.get("documents"));
                change.setAll(current);
                change.put("commitId", UUID.randomUUID().toString());
                ObjectNode receipt;
                try {
                    receipt = client.invoke("worker/commit", change);
                } catch (ApiException ex) {
                    throw ex;
                } catch (IOException lostAck) {
                    receipt = client.invoke("worker/commit", change);
                }
                work = receipt.get("work") instanceof ObjectNode next ? next : null;
            }
        } finally {
            heartbeat.cancel(true);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        if (polling != null && polling != Thread.currentThread()) polling.interrupt();
        heartbeats.shutdownNow();
        inference.shutdownNow();
    }
}
