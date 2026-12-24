package com.alibaba.agentrt;

import static com.alibaba.agentrt.Wire.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Client for the standalone Runtime. */
public final class AgentClient {
    public static final class ApiException extends IOException {
        public final String code;
        public final int status;

        ApiException(int status, String body) throws IOException {
            super("Runtime returned HTTP " + status);
            this.status = status;
            this.code = JSON.readTree(body).path("error").path("code").asText("HTTP");
        }
    }

    @FunctionalInterface
    interface EventHandler {
        boolean keepReading(JsonNode event) throws IOException, InterruptedException;
    }

    private final String endpoint;
    private final Supplier<String> token;
    private final HttpClient client =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public AgentClient(String endpoint, Supplier<String> token) {
        this.endpoint = endpoint.replaceFirst("/$", "");
        this.token = token;
    }

    private HttpRequest.Builder request(String method) {
        return HttpRequest.newBuilder(URI.create(endpoint + "/v1/" + method))
                .header("Authorization", "Bearer " + token.get());
    }

    public ObjectNode invoke(String method, ObjectNode data)
            throws IOException, InterruptedException {
        var req =
                request(method)
                        .timeout(Duration.ofSeconds(45))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(encode(data)))
                        .build();
        var res = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (res.statusCode() != 200) throw new ApiException(res.statusCode(), res.body());
        return decode(res.body());
    }

    public Session create(String sessionId, String agentId, String title)
            throws IOException, InterruptedException {
        return create(sessionId, agentId, null, title);
    }

    public Session create(String sessionId, String agentId, String version, String title)
            throws IOException, InterruptedException {
        var body = object().put("sessionId", sessionId).put("agentId", agentId).put("title", title);
        if (version != null) body.put("expectedAgentVersion", version);
        invoke("session/create", body);
        return open(sessionId);
    }

    /** A completion credential can report the result of a registered external job only. */
    public ObjectNode completeTool(String sessionId, String executionId, String handle,
            String receiptId, String status, JsonNode result) throws IOException, InterruptedException {
        var data = object().put("sessionId", sessionId).put("executionId", executionId)
                .put("handle", handle).put("receiptId", receiptId).put("status", status);
        data.set("result", result);
        return invoke("execution/complete", data);
    }

    public Session open(String id) {
        return new Session(id);
    }

    public final class Session {
        public final String sessionId;

        private Session(String sessionId) {
            this.sessionId = sessionId;
        }

        public ObjectNode command(String op, ObjectNode data)
                throws IOException, InterruptedException {
            return invoke("session/" + op, data.deepCopy().put("sessionId", sessionId));
        }

        public String submit(String requestId, String input)
                throws IOException, InterruptedException {
            return submit(requestId, input, null);
        }

        public String submit(String requestId, String input, Integer maxModelCalls)
                throws IOException, InterruptedException {
            return submit(requestId, input, maxModelCalls, null);
        }

        public String submit(String requestId, String input, Integer maxModelCalls, Integer maxTokensPerTurn)
                throws IOException, InterruptedException {
            var data = object().put("input", input).put("requestId", requestId);
            if (maxTokensPerTurn != null) data.put("maxTokensPerTurn", maxTokensPerTurn);
            if (maxModelCalls != null) data.put("maxModelCalls", maxModelCalls);
            return command("submit", data).required("turnId").asText();
        }

        /** Business input is persisted with the Turn and kept outside model arguments. */
        public ManagedTurn submitTurn(String requestId, String input, ObjectNode business)
                throws IOException, InterruptedException {
            var data = object().put("input", input).put("requestId", requestId);
            if (business != null) data.set("business", business.deepCopy());
            return new ManagedTurn(this, command("submit", data).required("turnId").asText());
        }

        public ObjectNode receipt(String requestId) throws IOException, InterruptedException {
            return command("receipt", object().put("requestId", requestId));
        }

        public ObjectNode snapshot() throws IOException, InterruptedException {
            return command("snapshot", object());
        }

        public ObjectNode checkpoints(String threadId, long after, int limit)
                throws IOException, InterruptedException {
            var args = object().put("after", after).put("limit", limit);
            if (threadId != null) args.put("threadId", threadId);
            return command("checkpoints", args);
        }

        public ObjectNode restore(
                String threadId, long position, long expectedPosition, String requestId)
                throws IOException, InterruptedException {
            var args = object().put("position", position).put("expectedPosition", expectedPosition)
                    .put("requestId", requestId);
            if (threadId != null) args.put("threadId", threadId);
            return command("restore", args);
        }

        public ObjectNode history(String threadId, String cursor, int limit)
                throws IOException, InterruptedException {
            return page("history", threadId, cursor, limit);
        }

        public ObjectNode events(String threadId, String cursor, int limit)
                throws IOException, InterruptedException {
            return page("events", threadId, cursor, limit);
        }

        private ObjectNode page(String name, String threadId, String cursor, int limit)
                throws IOException, InterruptedException {
            var args = object().put("limit", limit);
            if (threadId != null) args.put("threadId", threadId);
            if (cursor != null) args.put("cursor", cursor);
            return command(name, args);
        }

        public ObjectNode runs(String threadId, String cursor, int limit)
                throws IOException, InterruptedException {
            return page("runs", threadId, cursor, limit);
        }

        public ObjectNode jobs(String parentId, String cursor, int limit)
                throws IOException, InterruptedException {
            var args = object().put("limit", limit);
            if (parentId != null) args.put("parentId", parentId);
            if (cursor != null) args.put("cursor", cursor);
            return command("jobs", args);
        }

        public ObjectNode consume(String consumer, String threadId, int limit)
                throws IOException, InterruptedException {
            var args = object().put("consumer", consumer).put("limit", limit);
            if (threadId != null) args.put("threadId", threadId);
            return command("consume", args);
        }

        public ObjectNode ack(String consumer, String threadId, ObjectNode page, boolean reset)
                throws IOException, InterruptedException {
            var args = object().put("consumer", consumer).put("reset", reset)
                    .put("cursor", page.required("cursor").asText());
            if (page.hasNonNull("previous")) args.set("previous", page.required("previous"));
            if (threadId != null) args.put("threadId", threadId);
            return command("ack", args);
        }

        public ObjectNode cancelBatch(String requestId, String threadId, String... turnIds)
                throws IOException, InterruptedException {
            var data = object().put("requestId", requestId).put("threadId", threadId);
            data.set("turnIds", JSON.valueToTree(turnIds));
            return command("cancelBatch", data);
        }

        public ObjectNode message(String requestId, String threadId, String handler, String input)
                throws IOException, InterruptedException {
            var body = object().put("requestId", requestId).put("threadId", threadId).put("input", input);
            if (handler != null) body.put("handler", handler);
            return command("submit", body);
        }

        public ObjectNode turn(String turnId) throws IOException, InterruptedException {
            return command("turn", object().put("turnId", turnId));
        }

        public ObjectNode graph(String turnId) throws IOException, InterruptedException {
            return command("graph", object().put("turnId", turnId));
        }

        public ObjectNode usage(String turnId, String runId) throws IOException, InterruptedException {
            var query = object();
            if (turnId != null) query.put("turnId", turnId);
            if (runId != null) query.put("runId", runId);
            return command("usage", query);
        }

        public ObjectNode control(String turnId, String action, ObjectNode params)
                throws IOException, InterruptedException {
            var body = params.deepCopy().put("turnId", turnId).put("action", action);
            if (!body.has("requestId")) body.put("requestId", UUID.randomUUID().toString());
            return command("control", body);
        }

        public ObjectNode upload(String requestId, String name, byte[] content)
                throws IOException, InterruptedException {
            return command(
                    "upload",
                    object().put("requestId", requestId)
                            .put("name", name)
                            .put("base64", Base64.getEncoder().encodeToString(content)));
        }

        public byte[] download(String artifactId) throws IOException, InterruptedException {
            var file = command("download", object().put("artifactId", artifactId));
            return Base64.getDecoder().decode(file.required("base64").asText());
        }

        public ObjectNode approve(String turnId, String interaction, boolean allow)
                throws IOException, InterruptedException {
            return control(
                    turnId,
                    "approve",
                    object().put("interactionId", interaction).put("approved", allow));
        }

        public ObjectNode steer(String turnId, String input)
                throws IOException, InterruptedException {
            return control(turnId, "steer", object().put("input", input));
        }

        public ObjectNode cancel(String turnId) throws IOException, InterruptedException {
            return control(turnId, "cancel", object());
        }

        public AutoCloseable subscribe(
                String cursor, Consumer<JsonNode> listener, Consumer<Throwable> failure) {
            return subscribe(cursor, false, listener, failure);
        }

        /** Preview deltas are live only and must never advance the durable cursor. */
        public AutoCloseable subscribe(
                String cursor, boolean previews, Consumer<JsonNode> listener, Consumer<Throwable> failure) {
            return subscribeWhile(cursor, previews, event -> {
                listener.accept(event);
                return true;
            }, failure);
        }

        AutoCloseable subscribeWhile(
                String cursor, boolean previews, EventHandler listener, Consumer<Throwable> failure) {
            var stopped = new AtomicBoolean();
            var stream = new AtomicReference<InputStream>();
            var reader =
                    new Thread(
                            () -> {
                                String last = cursor;
                                int retry = 0;
                                while (!stopped.get()) {
                                    try {
                                        if (last == null) {
                                            var snap = snapshot();
                                            if (stopped.get() || !listener.keepReading(
                                                    object().put("type", "snapshot")
                                                            .set("data", snap))) return;
                                            last = snap.required("cursor").asText();
                                        }
                                        var req =
                                                request(
                                                                "session/watch?sessionId="
                                                                        + URLEncoder.encode(
                                                                                sessionId,
                                                                                StandardCharsets
                                                                                        .UTF_8)
                                                                        + (previews ? "&preview=true" : ""))
                                                        .header("Last-Event-ID", last)
                                                        .GET()
                                                        .build();
                                        var res =
                                                client.send(
                                                        req,
                                                        HttpResponse.BodyHandlers.ofInputStream());
                                        stream.set(res.body());
                                        try (var input =
                                                new BufferedReader(
                                                        new InputStreamReader(
                                                                res.body(),
                                                                StandardCharsets.UTF_8))) {
                                            if (stopped.get()) return;
                                            if (res.statusCode() == 410) {
                                                last = null;
                                                continue;
                                            }
                                            if (res.statusCode() != 200)
                                                throw new ApiException(
                                                        res.statusCode(), input.readLine());
                                            String line;
                                            while (!stopped.get()
                                                    && (line = input.readLine()) != null) {
                                                if (!line.startsWith("data:")) continue;
                                                var event = JSON.readTree(line.substring(5));
                                                if (event.has("error")) {
                                                    if ("RESET_REQUIRED"
                                                            .equals(
                                                                    event.at("/error/code")
                                                                            .asText())) {
                                                        last = null;
                                                        break;
                                                    }
                                                    throw new ApiException(403, line.substring(5));
                                                }
                                                if (!listener.keepReading(event)) return;
                                                if (!"preview".equals(event.path("type").asText()))
                                                    last = event.required("cursor").asText();
                                                retry = 0;
                                            }
                                        }
                                    } catch (InterruptedException ex) {
                                        Thread.currentThread().interrupt();
                                        return;
                                    } catch (Exception ex) {
                                        if (stopped.get()) return;
                                        if (ex instanceof ApiException api && api.status == 410) {
                                            last = null;
                                            continue;
                                        }
                                        if (!(ex instanceof IOException)
                                                || ex instanceof ApiException api
                                                        && api.status < 500) {
                                            failure.accept(ex);
                                            return;
                                        }
                                    }
                                    try {
                                        Thread.sleep(Math.min(10000, 200L << Math.min(6, retry++)));
                                    } catch (InterruptedException ex) {
                                        Thread.currentThread().interrupt();
                                        return;
                                    }
                                }
                            },
                            "agentrt-subscription");
            reader.setDaemon(true);
            reader.start();
            return () -> {
                stopped.set(true);
                reader.interrupt();
                var body = stream.getAndSet(null);
                if (body != null) body.close();
            };
        }
    }
}
