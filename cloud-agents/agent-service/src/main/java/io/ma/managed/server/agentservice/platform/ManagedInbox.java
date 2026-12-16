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
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.durable.store.RecordStore.Transaction;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedActivity;
import io.ma.managed.server.durable.ManagedActivity.Target;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;

/** User-scoped, rebuildable projections. A row is never an authorization grant. */
final class ManagedInbox {
    private static final String CARD = "platform:directory",
            REBUILD = "platform:index-rebuild",
            EVENTS = "platform:indexed:";
    private final RecordStore records;
    private final ManagedSessions sessions;
    private final ManagedTasks tasks;
    private final ManagedProfileStore profiles;
    private boolean indexed;

    ManagedInbox(
            RecordStore records,
            ManagedSessions sessions,
            ManagedTasks tasks,
            ManagedProfileStore profiles) {
        this.records = records;
        this.sessions = sessions;
        this.tasks = tasks;
        this.profiles = profiles;
    }

    static String scope(String user) {
        return ManagedActivity.bucket(user);
    }

    private static String sort(long time, String id) {
        return String.format(Locale.ROOT, "%019d:%s", Long.MAX_VALUE - time, id);
    }

    private static String title(JsonNode metadata, String id) {
        if (metadata == null) return id;
        String name = metadata.path("title").asText("");
        return name.isBlank() ? id : name;
    }

    static void register(Transaction session, ManagedProfile profile) {
        var key = profile.session().key();
        var tx = session.scope(ManagedTasks.scope(key));
        if (tx.get(CARD) != null) return;
        var created = session.get("platform:createdAt");
        long at = created == null ? 0 : created.asLong();
        var agent = profile.resolved().path("session");
        var card =
                (ObjectNode)
                        DurableJson.value(
                                Map.of(
                                        "key",
                                        key,
                                        "owner",
                                        profile.owner(),
                                        "tenant",
                                        profile.tenant(),
                                        "namespace",
                                        profile.namespace(),
                                        "sessionId",
                                        key.sessionId(),
                                        "title",
                                        title(session.get("platform:metadata"), key.sessionId()),
                                        "agentId",
                                        agent.path("agentId").asText(),
                                        "createdAt",
                                        at,
                                        "version",
                                        agent.path("agentVersion")
                                                .asInt(
                                                        session.get("platform:view") == null
                                                                ? 0
                                                                : session.get("platform:view")
                                                                        .path("agentVersion")
                                                                        .asInt()),
                                        "collaborative",
                                        profile.collaborative()));
        card.put("teamwork", profile.resolved().path("teamwork").asBoolean());
        card.put("updatedAt", at);
        tx.put(CARD, card);
        sync(tx, card);
    }

    private static List<String> users(Transaction tx, JsonNode card) {
        var all = new ArrayList<String>();
        all.add(card.required("owner").asText());
        var members = tx.get(ManagedAccess.MEMBERS);
        if (members != null)
            members.fields()
                    .forEachRemaining(
                            e -> {
                                if (e.getValue().path("expiresAt").asLong() > tx.now())
                                    all.add(e.getKey());
                            });
        return all;
    }

    private static void sync(Transaction tx, JsonNode card) {
        for (String user : users(tx, card)) upsert(tx.scope(scope(user)), card);
    }

    private static void upsert(Transaction bucket, JsonNode card) {
        String id = card.required("sessionId").asText();
        var previous = bucket.get("card:" + id);
        if (previous != null) {
            bucket.put("recent:" + previous.path("order").asText(), null);
            bucket.put("new:" + previous.path("order").asText(), null);
        }
        var row = (ObjectNode) card.deepCopy();
        String order = sort(row.path("updatedAt").asLong(), id);
        row.put("order", order);
        bucket.put("card:" + id, row);
        bucket.put("recent:" + order, row);
        var badge = bucket.get("badge:" + id);
        if (badge != null && badge.asInt() > 0) bucket.put("new:" + order, row);
    }

    static void touch(Transaction tx, SessionKey key) {
        rename(tx, key, null);
    }

    static void rename(Transaction tx, SessionKey key, JsonNode metadata) {
        var current = tx.get(CARD);
        if (current == null) return;
        ObjectNode card = current.deepCopy();
        if (metadata != null) card.put("title", title(metadata, key.sessionId()));
        card.put("updatedAt", tx.now());
        tx.put(CARD, card);
        sync(tx, card);
    }

    static void invite(Transaction tx, String user, SessionKey key) {
        var card = tx.get(CARD);
        if (card != null) upsert(tx.scope(scope(user)), card);
        rebuild(tx, key);
    }

    static void remove(Transaction tx, String user, SessionKey key) {
        var b = tx.scope(scope(user));
        var card = b.get("card:" + key.sessionId());
        if (card != null) {
            b.put("recent:" + card.path("order").asText(), null);
            b.put("new:" + card.path("order").asText(), null);
        }
        b.put("card:" + key.sessionId(), null);
    }

    static void rebuild(Transaction tx, SessionKey key) {
        tx.schedule(REBUILD, key.sessionId(), tx.now(), DurableJson.value(key));
    }

    void backfill() {
        if (indexed) return;
        String state = "platform:inbox-migration:v3";
        String after =
                records.snapshot(
                        state, tx -> tx.get("cursor") == null ? "" : tx.get("cursor").asText());
        if ("done".equals(after)) {
            indexed = true;
            return;
        }
        var keys = profiles.sessions(after, 16);
        for (var key : keys) {
            if (key.sessionId().startsWith("child-")) continue;
            try {
                var profile = profiles.get(key);
                records.transaction(
                        key.storageKey(),
                        tx -> {
                            var root = tx.scope(ManagedTasks.scope(key));
                            SessionIndex.backfill(tx, profile);
                            if (root.get(CARD) == null && !"deleted".equals(state(root))) {
                                register(tx, profile);
                                rebuild(root, key);
                            }
                            return null;
                        });
            } catch (DurableException missing) {
                if (missing.code() != DurableException.Code.NOT_FOUND) throw missing;
            }
        }
        String next =
                keys.size() < 16
                        ? "done"
                        : "platform-session:" + keys.get(keys.size() - 1).sessionId();
        records.transaction(
                state,
                tx -> {
                    if (after.equals(tx.get("cursor") == null ? "" : tx.get("cursor").asText()))
                        tx.put("cursor", DurableJson.value(next));
                    return null;
                });
    }

    private static String state(Transaction tx) {
        var value = tx.get("platform:lifecycle");
        return value == null ? "active" : value.asText();
    }

    void project() {
        for (String queue : List.of(ManagedActivity.QUEUE, REBUILD)) {
            for (var work : records.ready(queue, queue.equals(REBUILD) ? 8 : 64)) {
                try {
                    if (queue.equals(REBUILD)) {
                        var key = DurableJson.convert(work.value(), SessionKey.class);
                        List<TurnView> turns = sessions.turns(key);
                        records.transaction(
                                work.scope(),
                                tx -> {
                                    for (var turn : turns)
                                        ManagedActivity.enqueue(tx, new Target(key, turn.turnId()));
                                    tx.schedule(queue, work.workId(), -1, null);
                                    return null;
                                });
                    } else refresh(DurableJson.convert(work.value(), Target.class));
                } catch (RuntimeException e) {
                    boolean gone =
                            e instanceof DurableException de
                                    && de.code() == DurableException.Code.NOT_FOUND;
                    if (!gone)
                        System.getLogger(getClass().getName())
                                .log(System.Logger.Level.WARNING, "Index refresh deferred", e);
                    records.transaction(
                            work.scope(),
                            tx -> {
                                tx.schedule(
                                        queue,
                                        work.workId(),
                                        gone ? -1 : tx.now() + 5000,
                                        gone ? null : work.value());
                                return null;
                            });
                }
            }
        }
    }

    private static ObjectNode row(SessionKey root, ManagedTasks.Task task, String interaction) {
        String id =
                DurableJson.hash(
                        List.of(
                                root,
                                task.sessionId(),
                                task.runId(),
                                interaction == null ? task.status() : interaction));
        var event =
                (ObjectNode)
                        DurableJson.value(
                                Map.of(
                                        "id",
                                        id,
                                        "sessionId",
                                        root.sessionId(),
                                        "rootRunId",
                                        task.rootRunId(),
                                        "taskId",
                                        task.sessionId(),
                                        "runId",
                                        task.runId(),
                                        "worker",
                                        task.worker(),
                                        "status",
                                        task.status()));
        if (interaction != null) event.put("interactionId", interaction);
        return event;
    }

    private void refresh(Target target) {
        var key = target.key();
        String run = target.run(), marker = ManagedActivity.WATCH + run;
        var revision = records.snapshot(ManagedTasks.scope(key), tx -> tx.get(marker));
        if (revision == null) return;
        var tree = tasks.tree(key, run);
        boolean settled =
                tree.tasks().stream().allMatch(t -> TurnStatus.valueOf(t.status()).terminal());
        var rows = new ArrayList<ObjectNode>();
        for (var task : tree.tasks()) {
            if (task.pending().isEmpty()) rows.add(row(key, task, null));
            else for (var item : task.pending()) rows.add(row(key, task, item.id()));
        }
        records.transaction(
                ManagedTasks.scope(key),
                tx -> {
                    if (!revision.equals(tx.get(marker))) return null;
                    var card = tx.get(CARD);
                    if (card == null) return null;
                    var source = tx.get(TurnAdmissions.RUN + run);
                    var dispatch = tx.get(ManagedActivity.DELIVERY + run);
                    for (var row : rows) {
                        if (source != null && source.path("actor").has("source"))
                            row.put(
                                    "channel",
                                    source.path("actor").path("source").path("channel").asText());
                        if (dispatch != null) row.put("deliveryId", dispatch.path("id").asText());
                        var decision =
                                tx.get("platform:team-decision:" + row.path("taskId").asText());
                        if (decision != null) {
                            if (decision.has("issueId"))
                                row.put("issueId", decision.path("issueId").asText());
                            String stage = decision.path("state").asText();
                            if (List.of("REAUTH_REQUIRED", "NOT_FOUND", "UNKNOWN").contains(stage))
                                row.put("reason", stage);
                        }
                    }
                    String digest = DurableJson.hash(rows);
                    String part = EVENTS + run;
                    var prior = tx.get(part);
                    boolean changed =
                            prior == null || !prior.path("digest").asText().equals(digest);
                    long at = changed ? tx.now() : prior.path("updatedAt").asLong();
                    if (changed)
                        tx.put(part, DurableJson.value(Map.of("digest", digest, "updatedAt", at)));
                    for (String user : users(tx, card)) {
                        var bucket = tx.scope(scope(user));
                        String watch = "watch:" + key.sessionId() + ":" + run;
                        if (settled) bucket.put(watch, null);
                        else if (bucket.get(watch) == null)
                            bucket.put(watch, DurableJson.value(target));
                        var last = bucket.get("group:" + key.sessionId() + ":" + run);
                        if (changed || last == null || !digest.equals(last.path("digest").asText()))
                            replace(bucket, key.sessionId(), run, rows, digest, at, last);
                    }
                    if (changed) touch(tx, key);
                    tx.put(
                            marker,
                            settled ? null : DurableJson.value(UUID.randomUUID().toString()));
                    tx.schedule(
                            ManagedActivity.QUEUE,
                            run,
                            settled ? -1 : tx.now() + (tree.pending() > 0 ? 2500 : 800),
                            settled ? null : DurableJson.value(target));
                    return null;
                });
    }

    private static void replace(
            Transaction b,
            String sid,
            String run,
            List<ObjectNode> rows,
            String digest,
            long at,
            JsonNode old) {
        if (old != null)
            for (var previous : old.path("keys")) {
                String key = previous.asText();
                var event = b.get(key);
                if (event != null) {
                    b.put("ref:" + event.path("id").asText(), null);
                    unread(b, event, false);
                    b.put(key, null);
                }
            }
        var keys = new ArrayList<String>();
        for (var event : rows) {
            String id = event.path("id").asText();
            String key = "event:" + (pending(event) ? "0:" : "1:") + sort(at, id);
            keys.add(key);
            ObjectNode row = event.deepCopy();
            row.put("updatedAt", at);
            b.put(key, row);
            b.put("ref:" + id, DurableJson.value(key));
            if ((pending(row) || TurnStatus.valueOf(row.path("status").asText()).terminal())
                    && b.get("read:" + id) == null) unread(b, row, true);
        }
        b.put(
                "group:" + sid + ":" + run,
                DurableJson.value(Map.of("keys", keys, "digest", digest)));
    }

    private static boolean pending(JsonNode event) {
        return event.has("interactionId") || event.has("reason");
    }

    private static void unread(Transaction b, JsonNode event, boolean value) {
        String id = event.required("id").asText(), part = "unread:" + id;
        if ((b.get(part) != null) == value) return;
        b.put(part, value ? DurableJson.value(true) : null);
        String count = "badge:" + event.required("sessionId").asText();
        int n = b.get(count) == null ? 0 : b.get(count).asInt();
        int next = Math.max(0, n + (value ? 1 : -1));
        b.put(count, DurableJson.value(next));
        if ((n == 0) != (next == 0)) {
            var card = b.get("card:" + event.required("sessionId").asText());
            if (card != null) b.put("new:" + card.path("order").asText(), next > 0 ? card : null);
        }
    }

    private String access(JsonNode card, String user, HttpHeaders headers, String lifecycle) {
        var key = DurableJson.convert(card.required("key"), SessionKey.class);
        var tenant = headers.getFirst("X-Managed-Agents-Tenant");
        var ns = headers.getFirst("X-Managed-Agents-Namespace");
        if (tenant != null && !tenant.equals(card.path("tenant").asText())) return "";
        String expected =
                card.path("collaborative").asBoolean()
                        ? "personal-"
                                + ObjectStore.digest(user.getBytes(StandardCharsets.UTF_8))
                                        .substring(0, 20)
                        : card.path("namespace").asText();
        if (ns != null && !ns.equals(expected)) return "";
        try {
            sessions.freshPolicy(key);
            return records.snapshot(
                    ManagedTasks.scope(key),
                    tx -> {
                        String state = state(tx);
                        if (state.equals("deleted")
                                || !lifecycle.equals("all") && !state.equals(lifecycle)) return "";
                        var actor =
                                (ObjectNode)
                                        DurableJson.value(
                                                Map.of(
                                                        "user",
                                                        user,
                                                        "internal",
                                                        false,
                                                        "key_hash",
                                                        ""));
                        String owner = card.path("owner").asText();
                        if (card.path("collaborative").asBoolean() && !owner.equals(user)) {
                            var members = tx.get(ManagedAccess.MEMBERS);
                            if (members == null || !members.has(user)) return "";
                            actor.set("grant", members.path(user).path("grant"));
                        }
                        String role =
                                ManagedAccess.authorize(
                                        tx,
                                        owner,
                                        actor,
                                        ManagedProfileStore.currentPolicy(tx),
                                        "read");
                        return role + "/" + state;
                    });
        } catch (SecurityException denied) {
            return "";
        } catch (DurableException missing) {
            if (missing.code() != DurableException.Code.NOT_FOUND) throw missing;
            return "";
        }
    }

    Object handle(String user, HttpHeaders headers, JsonNode payload) {
        String bucket = scope(user);
        boolean recent = "recent".equals(payload.path("view").asText());
        String filter = payload.path("filter").asText("all");
        String lifecycle = recent ? payload.path("lifecycle").asText("active") : "active";
        String q = payload.path("q").asText("").trim().toLowerCase(Locale.ROOT);
        int limit = payload.path("limit").asInt(40);
        if (!List.of("tasks", "recent").contains(payload.path("view").asText("tasks"))
                || recent && !List.of("unread", "all").contains(filter)
                || limit < 1
                || limit > 100
                || q.length() > 160
                || !List.of("active", "archived", "all").contains(lifecycle)
                || !List.of("pending", "notifications", "unread", "all").contains(filter))
            throw new IllegalArgumentException("Bad filter or limit");
        var read = payload.path("read");
        if (read.size() > 1000
                || payload.has("notifications") && !payload.path("notifications").isBoolean())
            throw new IllegalArgumentException("Invalid receipt");
        if (read.isArray() || payload.has("notifications"))
            records.transaction(
                    bucket,
                    tx -> {
                        if (payload.has("notifications"))
                            tx.put("notifications", payload.get("notifications"));
                        for (var id : read) {
                            var ref = tx.get("ref:" + id.asText());
                            if (ref == null) continue;
                            var event = tx.get(ref.asText());
                            if (event != null) {
                                tx.put("read:" + id.asText(), DurableJson.value(true));
                                unread(tx, event, false);
                            }
                        }
                        return null;
                    });
        // Compatibility callers expect the current approval right after a command.
        if (!recent && !payload.has("after") && !payload.has("view"))
            for (var w : records.readParts(bucket, "watch:", null, 8))
                refresh(DurableJson.convert(w.value(), Target.class));
        String prefix =
                recent
                        ? (filter.equals("unread") ? "new:" : "recent:")
                        : filter.equals("pending")
                                ? "event:0:"
                                : filter.equals("notifications") ? "event:1:" : "event:";
        String after = payload.path("after").asText("");
        if (!after.isEmpty() && !after.startsWith(prefix))
            throw new IllegalArgumentException("Invalid cursor");
        var result = new ArrayList<ObjectNode>();
        var grants = new HashMap<String, String>();
        String next = null;
        for (int batch = 0; batch < 8; batch++) {
            int size = q.isEmpty() ? Math.min(100, Math.max(20, limit + 1)) : 100;
            var page = records.readParts(bucket, prefix, after.isEmpty() ? null : after, size);
            if (page.isEmpty()) {
                next = null;
                break;
            }
            // Search compact index entries first. A miss does not need to
            // read the session, policy, unread counters or any message content.
            var matches =
                    recent && !q.isEmpty()
                            ? page.stream()
                                    .filter(
                                            part -> {
                                                var row = part.value();
                                                return (row.path("title").asText()
                                                                + " "
                                                                + row.path("sessionId").asText())
                                                        .toLowerCase(Locale.ROOT)
                                                        .contains(q);
                                            })
                                    .toList()
                            : page;
            if (matches.isEmpty()) {
                after = page.get(page.size() - 1).key();
                next = page.size() == size ? after : null;
                if (next == null) break;
                continue;
            }
            var candidates =
                    records.snapshot(
                            bucket,
                            tx -> {
                                var fields = new HashSet<String>();
                                for (var p : matches) {
                                    String sid = p.value().path("sessionId").asText();
                                    fields.add("card:" + sid);
                                    fields.add("badge:" + sid);
                                    if (!recent)
                                        fields.add("unread:" + p.value().path("id").asText());
                                }
                                tx.prefetch(new ArrayList<>(fields));
                                var rows = new HashMap<String, ObjectNode>();
                                for (var p : matches) {
                                    var event = p.value();
                                    String sid = event.path("sessionId").asText();
                                    var card = tx.get("card:" + sid);
                                    if (card == null
                                            || payload.path("sharedOnly").asBoolean()
                                                    && (!card.path("collaborative").asBoolean()
                                                            || user.equals(
                                                                    card.path("owner").asText()))
                                            || recent
                                                    && !event.path("order")
                                                            .equals(card.path("order"))) continue;
                                    if (recent
                                            && payload.hasNonNull("agentId")
                                            && !payload.get("agentId").equals(card.get("agentId")))
                                        continue;
                                    if (!recent
                                            && !q.isEmpty()
                                            && !(card.path("title").asText()
                                                            + " "
                                                            + sid
                                                            + " "
                                                            + event.path("worker").asText("")
                                                            + " "
                                                            + event.path("issueId").asText("")
                                                            + " "
                                                            + event.path("runId").asText(""))
                                                    .toLowerCase(Locale.ROOT)
                                                    .contains(q)) continue;
                                    ObjectNode row = event.deepCopy();
                                    var badge = tx.get("badge:" + sid);
                                    row.put("title", card.path("title").asText());
                                    row.put(
                                            "unread",
                                            recent
                                                    ? badge != null && badge.asInt() > 0
                                                    : tx.get("unread:" + event.path("id").asText())
                                                            != null);
                                    if (filter.equals("unread") && !row.path("unread").asBoolean())
                                        continue;
                                    if (recent)
                                        row.put("unreadCount", badge == null ? 0 : badge.asInt());
                                    row.set("_card", card);
                                    rows.put(p.key(), row);
                                }
                                return rows;
                            });
            for (var entry : page) {
                var row = candidates.get(entry.key());
                if (row != null) {
                    var card = row.remove("_card");
                    String permission =
                            grants.computeIfAbsent(
                                    row.path("sessionId").asText(),
                                    ignored -> access(card, user, headers, lifecycle));
                    if (!permission.isEmpty()) {
                        String[] split = permission.split("/");
                        if (!payload.path("sharedOnly").asBoolean() || !"owner".equals(split[0])) {
                            if (result.size() == limit) return page(bucket, result, after);
                            if (recent) {
                                row.remove(List.of("owner", "key", "tenant", "namespace", "order"));
                                row.put("lifecycle", split[1]);
                                if (card.path("collaborative").asBoolean())
                                    row.put("role", split[0]);
                            } else
                                row.put(
                                        "canRespond",
                                        pending(row)
                                                && List.of("owner", "approver").contains(split[0]));
                            result.add(row);
                        }
                    }
                }
                after = entry.key();
            }
            next = page.size() == size ? after : null;
            if (next == null) break;
        }
        return page(bucket, result, next);
    }

    record Page(List<ObjectNode> items, boolean notifications, String nextCursor) {}

    private Page page(String bucket, List<ObjectNode> result, String next) {
        return records.snapshot(
                bucket,
                tx ->
                        new Page(
                                result,
                                tx.get("notifications") == null
                                        || tx.get("notifications").asBoolean(),
                                next));
    }
}
