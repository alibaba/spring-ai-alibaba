package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.*;

import com.alibaba.cloud.ai.durable.AgentClient.ApiException;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class WorkerHost implements AutoCloseable {
    private final AgentClient client;
    private final HarnessAdapter adapter;
    private final ScheduledExecutorService heartbeats =
            Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();

    public WorkerHost(AgentClient client, HarnessAdapter adapter) {
        this.client = client;
        this.adapter = adapter;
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
                    change =
                            "decide".equals(work.path("phase").asText())
                                    ? object().put("kind", "decision")
                                    : adapter.step(
                                    work,
                                    chunk -> {
                                        if (lost.get() || closed.get()) return;
                                        try {
                                            client.invoke(
                                                    "worker/preview",
                                                    current.deepCopy().put("text", chunk));
                                        } catch (InterruptedException ex) {
                                            Thread.currentThread().interrupt();
                                        } catch (IOException ignored) {
                                            /* previews are advisory */
                                        }
                                    });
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
        closed.set(true);
        heartbeats.shutdownNow();
    }
}
