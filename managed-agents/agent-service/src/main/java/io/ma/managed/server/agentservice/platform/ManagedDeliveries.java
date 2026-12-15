/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.ma.managed.server.agentservice.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedActivity;
import io.ma.managed.server.durable.ManagedProfile;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The Turn admission owns the delivery ID. Only the original channel can lease its summary. */
final class ManagedDeliveries {
    private final RecordStore records;
    private final AgentExecution runtime;

    ManagedDeliveries(RecordStore records, AgentExecution runtime) {
        this.records = records;
        this.runtime = runtime;
    }

    private static boolean sender(JsonNode actor, JsonNode source) {
        return actor.path("user").equals(source.path("user"))
                && actor.path("grant").equals(source.path("grant"))
                && actor.path("connection").equals(source.path("connection"))
                && actor.path("source").equals(source.path("source"));
    }

    private static ObjectNode safe(JsonNode row) {
        ObjectNode view = row.deepCopy();
        view.remove(List.of("lease", "ack", "command"));
        return view;
    }

    private static ObjectNode update(
            RecordStore.Transaction tx, String part, ObjectNode row, String state) {
        row.put("state", state).put("updatedAt", tx.now());
        tx.put(part, row);
        return safe(row);
    }

    Object handle(
            ManagedProfile profile, JsonNode actor, String op, JsonNode payload, String command) {
        var key = profile.session().key();
        boolean owner = profile.owner().equals(actor.path("user").asText());
        boolean channel = actor.has("source");
        if (!actor.path("key_hash").asText().isEmpty() || key.sessionId().startsWith("child-"))
            throw new SecurityException("User or channel required");
        String scope = ManagedTasks.scope(key);
        if (op.equals("deliveries")) {
            if (channel) throw new SecurityException("User login required");
            return records.snapshot(
                    scope,
                    tx -> {
                        if (profile.collaborative())
                            SessionSharing.role(tx, profile, actor, "read");
                        String after = payload.path("after").asText("");
                        if (!after.isEmpty() && !after.startsWith(ManagedActivity.DELIVERY))
                            throw new IllegalArgumentException("Bad cursor");
                        var page =
                                tx.parts(
                                        ManagedActivity.DELIVERY,
                                        after.isEmpty() ? null : after,
                                        50);
                        var items = new ArrayList<ObjectNode>();
                        for (var part : page) {
                            var row = part.value();
                            var admitted =
                                    tx.get(TurnAdmissions.RUN + row.required("runId").asText());
                            if (admitted == null) continue;
                            var origin = admitted.path("actor");
                            if (owner
                                    || actor.path("user").equals(origin.path("user"))
                                            && actor.path("grant").equals(origin.path("grant")))
                                items.add(safe(row));
                        }
                        return Map.of(
                                "items",
                                items,
                                "nextCursor",
                                page.size() == 50 ? page.get(49).key() : "");
                    });
        }
        String run = payload.required("runId").asText();
        if (run.isBlank()) throw new IllegalArgumentException("Original Run required");
        var turn = runtime.turn(key, run);
        return records.transaction(
                scope,
                tx -> {
                    String part = ManagedActivity.DELIVERY + run;
                    var saved = tx.get(part);
                    if (saved == null) throw new SecurityException("No delivery for this channel");
                    ObjectNode row = saved.deepCopy();
                    var origin = tx.get(TurnAdmissions.RUN + run).required("actor");
                    String state = row.path("state").asText();
                    if (op.equals("retryDelivery")) {
                        if (!owner || channel) throw new SecurityException("Owner login required");
                        if (profile.collaborative())
                            SessionSharing.role(tx, profile, origin, "read");
                        if (command.equals(row.path("command").asText())) return safe(row);
                        if (!List.of("FAILED", "UNCERTAIN").contains(state)
                                || !row.required("id").equals(payload.required("id"))
                                || row.path("attempts").asInt()
                                        != payload.required("attempts").asInt()) throw conflict();
                        row.put("command", command).put("nextAttempt", tx.now()).put("failures", 0);
                        return update(tx, part, row, "RETRY");
                    }
                    if (!channel || !sender(actor, origin))
                        throw new SecurityException("Original channel required");
                    if (profile.collaborative()) SessionSharing.role(tx, profile, origin, "read");
                    if (op.equals("ackDelivery")) {
                        String lease = payload.required("lease").asText();
                        String digest = DurableJson.hash(payload);
                        if (digest.equals(row.path("ack").asText())) return safe(row);
                        // A durably recorded receipt may reach us after expiry. It is
                        // still authoritative until a different lease wins the transaction.
                        if (!"LEASED".equals(state)
                                || lease.isBlank()
                                || !row.path("lease").asText().equals(lease)) throw conflict();
                        row.remove(List.of("lease", "leaseUntil"));
                        row.put("ack", digest);
                        String receipt = payload.path("receipt").asText("");
                        if (!receipt.isBlank() && receipt.length() <= 512) {
                            row.put("receipt", receipt).put("deliveredAt", tx.now());
                            return update(tx, part, row, "DELIVERED");
                        }
                        if (payload.path("uncertain").asBoolean())
                            return update(tx, part, row, "UNCERTAIN");
                        if (!payload.path("failed").asBoolean())
                            throw new IllegalArgumentException("Receipt or failure required");
                        int failures = row.path("failures").asInt() + 1;
                        row.put("failures", failures)
                                .put(
                                        "nextAttempt",
                                        tx.now() + 1000L * (1 << Math.min(failures - 1, 8)));
                        return update(tx, part, row, failures >= 6 ? "FAILED" : "RETRY");
                    }
                    if (!op.equals("claimDelivery"))
                        throw new IllegalArgumentException("Invalid delivery operation");
                    if (List.of("DELIVERED", "FAILED", "SUPPRESSED", "UNCERTAIN").contains(state))
                        return safe(row);
                    if (!turn.status().terminal()
                            || tx.now() < row.path("nextAttempt").asLong()
                            || tx.now() < row.path("leaseUntil").asLong()) return safe(row);
                    if ("LEASED".equals(state)
                            && "dingtalk".equals(row.path("channel").asText())
                            && !actor.has("connection")) return update(tx, part, row, "UNCERTAIN");
                    var enabled =
                            tx.scope(ManagedActivity.bucket(origin.required("user").asText()))
                                    .get("notifications");
                    if (enabled != null && !enabled.asBoolean())
                        return update(tx, part, row, "SUPPRESSED");
                    String status = turn.status().name();
                    String label =
                            switch (status) {
                                case "SUCCEEDED" -> "已完成";
                                case "FAILED" -> "执行失败";
                                case "CANCELLED" -> "已取消";
                                default -> "已结束";
                            };
                    row.put("status", status)
                            .put("attempts", row.path("attempts").asInt() + 1)
                            .put("lease", UUID.randomUUID().toString())
                            .put("leaseUntil", tx.now() + 45000);
                    row.remove("nextAttempt");
                    var grant = update(tx, part, row, "LEASED");
                    // Only metadata crosses the trust boundary, never prompts, outputs or tool
                    // parameters.
                    return grant.put("lease", row.path("lease").asText())
                            .put("summary", "任务" + label + " · " + run)
                            .put(
                                    "link",
                                    "/personal.html?session=" + key.sessionId() + "&run=" + run);
                });
    }

    private static DurableException conflict() {
        return new DurableException(
                DurableException.Code.CONFLICT, "Delivery lease or revision changed");
    }
}
