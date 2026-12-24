package com.alibaba.agentrt;

import static com.alibaba.agentrt.Wire.JSON;
import static com.alibaba.agentrt.Wire.object;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** An optional JVM tool host for managed Codex, Pi and other external Workers. */
public final class HandsWorker implements AutoCloseable {
    public record Job(String executionId, String subject, String sessionId, String turnId,
            ObjectNode args, AtomicBoolean canceled) {}

    @FunctionalInterface
    public interface Tool {
        JsonNode run(Job job) throws Exception;

        /** Query the external operation by executionId. Null means the outcome cannot be proven. */
        default JsonNode recover(Job job) throws Exception { return null; }
    }

    private final AgentClient client;
    private final String endpoint;
    private final String workspace;
    private final String manifest;
    private final Map<String, Tool> tools;
    private final Connection db;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Thread poller;

    public HandsWorker(String endpoint, Supplier<String> token, Path database, String workspace,
            String manifest, Map<String, Tool> tools) throws SQLException {
        this.endpoint = endpoint;
        this.client = new AgentClient(endpoint, token);
        this.workspace = workspace;
        this.manifest = manifest;
        this.tools = Map.copyOf(tools);
        this.poller = new Thread(this::poll, "agentrt-java-hands");
        db = DriverManager.getConnection("jdbc:sqlite:" + database.toAbsolutePath());
        try (var sql = db.createStatement()) {
            sql.execute("PRAGMA synchronous=FULL");
            sql.execute("CREATE TABLE IF NOT EXISTS hands_receipts (eid TEXT PRIMARY KEY, identity TEXT NOT NULL, result TEXT)");
        } catch (SQLException ex) {
            db.close();
            throw ex;
        }
    }

    public HandsWorker start() {
        if (closed.get()) throw new IllegalStateException("Hands Worker is closed");
        poller.start();
        return this;
    }

    private void poll() {
        var ping = object().put("workspace", workspace);
        if (manifest != null) ping.put("manifest", manifest);
        ping.set("tools", JSON.valueToTree(tools.keySet()));
        var heartbeat = Executors.newScheduledThreadPool(2);
        try {
            var lease = client.invoke("execution/heartbeat", ping).required("leaseMs").asLong();
            heartbeat.scheduleWithFixedDelay(() -> {
                try {
                    client.invoke("execution/heartbeat", ping);
                } catch (IOException ignored) {
                    // A missed heartbeat removes availability. Re-advertise on the next tick.
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }, lease, lease, TimeUnit.MILLISECONDS);
            while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    var response = client.invoke("execution/claim", object().put("waitMs", 10000));
                    if (!(response.get("job") instanceof ObjectNode job)) continue;
                    var key = object();
                    for (String field : List.of("sessionId", "executionId", "iteration"))
                        key.set(field, job.required(field));
                    var stop = new AtomicBoolean();
                    var renewal = heartbeat.scheduleWithFixedDelay(() -> {
                        try {
                            if (client.invoke("execution/renew", key).path("cancel").asBoolean())
                                stop.set(true);
                        } catch (Exception ex) {
                            stop.set(true);
                        }
                    }, lease / 3, lease / 3, TimeUnit.MILLISECONDS);
                    try {
                        var command = execute(job, key, stop);
                        command.setAll(key);
                        command.put("receiptId", UUID.randomUUID().toString());
                        client.invoke("execution/observe", command);
                    } finally {
                        renewal.cancel(true);
                    }
                } catch (IOException ex) {
                    if (ex instanceof AgentClient.ApiException api && (api.status == 401 || api.status == 403))
                        throw ex;
                    Thread.sleep(500); // Reclaim with the stored receipt after a lost acknowledgement.
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException | SQLException ex) {
            throw new IllegalStateException("Java Hands Worker stopped", ex);
        } finally {
            heartbeat.shutdownNow();
        }
    }

    private static ObjectNode unknown() {
        return object().put("status", "unknown").put("reason", "Java tool outcome unconfirmed");
    }

    ObjectNode execute(ObjectNode job, ObjectNode key, AtomicBoolean stop)
            throws SQLException, IOException, InterruptedException {
        var binding = job.required("binding");
        var tool = tools.get(job.required("name").asText());
        String action = job.required("action").asText();
        if (tool == null || (binding.has("workspace") && !binding.get("workspace").asText().equals(workspace))
                || (binding.has("manifest") && !binding.get("manifest").asText().equals(manifest)))
            return action.equals("start") ? object().put("status", "failed").put("result", "Tool binding denied")
                    : unknown();
        String eid = job.required("executionId").asText();
        var identity = object().put("endpoint", endpoint);
        for (String field : List.of("target", "sessionId", "subject", "binding", "name", "args"))
            identity.set(field, job.required(field));
        boolean fresh;
        try (var insert = db.prepareStatement("INSERT OR IGNORE INTO hands_receipts(eid,identity) VALUES(?,?)")) {
            insert.setString(1, eid);
            insert.setString(2, identity.toString());
            fresh = insert.executeUpdate() == 1;
        }
        if (!fresh) {
            try (var select = db.prepareStatement("SELECT identity,result FROM hands_receipts WHERE eid=?")) {
                select.setString(1, eid);
                try (var row = select.executeQuery()) {
                    if (!row.next() || !identity.equals(JSON.readTree(row.getString(1)))) return unknown();
                    if (row.getString(2) != null) return (ObjectNode) JSON.readTree(row.getString(2));
                }
            }
        }
        boolean start = fresh && action.equals("start");
        if (start) {
            var permission = client.invoke("execution/renew", key.deepCopy().put("admit", true));
            if (!"allowed".equals(permission.path("admission").asText()) || stop.get()) return unknown();
        }
        var context = new Job(eid, job.required("subject").asText(), job.required("sessionId").asText(),
                job.required("turnId").asText(), (ObjectNode) job.required("args"), stop);
        JsonNode value;
        try {
            value = start ? tool.run(context) : tool.recover(context);
        } catch (InterruptedException ex) {
            throw ex;
        } catch (Exception ex) {
            return unknown();
        }
        if (value == null) return unknown();
        ObjectNode report = object().put("status", "succeeded").set("result", value);
        try (var save = db.prepareStatement("UPDATE hands_receipts SET result=? WHERE eid=? AND result IS NULL")) {
            save.setString(1, report.toString());
            save.setString(2, eid);
            if (save.executeUpdate() != 1) return unknown();
        }
        return report;
    }

    @Override
    public void close() throws SQLException {
        if (!closed.compareAndSet(false, true)) return;
        poller.interrupt();
        try {
            poller.join(5000);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } finally {
            db.close();
        }
    }
}
