---
title: "Subscriptions across replicas and long sessions"
sidebar_label: "Subscriptions and long sessions"
description: "Restore a view across replicas, coalesce reads, isolate slow clients and use separate history and event cursors."
---

# Subscriptions across replicas and long sessions

A terminal, browser and editor can open the same session at once. Each client saves its own progress. After a restart or a load balancer change, a different replica can resume delivery from the session ID and cursor while the original task continues.

![Two clients resume through different replicas using the same execution store](/img/docs-3.0/subscriptions.svg)

## What to persist

| Action | State to use | Next step |
| --- | --- | --- |
| Open a long session | Windowed snapshot and `cursor` | Render the snapshot and subscribe to changes after that position |
| Scroll back | `historyCursor` | Read messages backward and continue with the cursor from that page |
| Reconnect | Saved view and last processed event cursor | Subscribe to the same session and Thread scope |
| Replace an execution instance | Checkpoints, tool results and waits in Runtime | A compatible Worker [reclaims the Turn](scheduling.md) |

Start with `windowSize: 40` and `includeMessages: true`. The window accepts 1 to 250. With 40, Runtime returns the latest 40 Turns, older unfinished Turns and up to 80 recent messages. Older approvals remain actionable. History and live updates can advance independently. Omit the window size for a full snapshot.

Persist each committed change and the updated cursor together. Keep separate views by device, service, tenant, identity, session and Thread. If only the cursor survives, load a fresh snapshot. **Previews update the display without advancing the committed cursor.**

## Choose an endpoint

- For direct Runtime access, use `POST /v1/session/snapshot` and open SSE via `GET /v1/session/watch`. The server gives `Last-Event-ID` precedence over `cursor`. An event position outside retention returns `410 RESET_REQUIRED`. Load a new snapshot and subscribe from its position. Expired intermediate events cannot be replayed individually.
- With Cloud Agents, call `GET /v1/sessions/{id}?windowSize=40` and `GET /v1/sessions/{id}/events/stream` through Gateway. Agent Service checks access and projects platform events. See [managed sessions](../cloud/sessions.md).
- The [Agent SDK](../sdk/events.md) exposes snapshots and updates through `watch`. Close the subscription when leaving the view. Send a separate cancellation command to stop the task.

## How replicas observe the same progress

PostgreSQL stores committed events. Replicas send wake identifiers over `LISTEN/NOTIFY` and read the database at each subscriber’s cursor. Notifications can merge or disappear. Idle direct subscriptions check again after at most 2 seconds with a connected notification channel or 500 milliseconds without one. A write can wake them earlier.

Each Runtime replica coalesces reads arriving within 5 milliseconds when tenant, identity kind, delegation mode, session, Thread, cursor and page size match. Each batch still checks access for each reader. A client catching up from an older position does not hold back current readers.

For cross-replica previews, configure the same `AGENTRT_PREVIEW_KEY` of at least 32 characters on replicas in the cluster. Encrypted previews travel separately from committed events. Each replica retains up to 64 previews from the last 2 seconds per session and 512 in total.

## What happens to a slow client

Direct Runtime SSE pages default to 200 events with a payload budget of 512 KiB. A single oversized event is sent whole. When a write stalls, Runtime pauses the next page for that connection and may drop previews. After 15 seconds of sustained backpressure, it closes the connection. Resume from the last processed cursor.

To investigate latency, compare the increases in `session_readers_total` and `session_page_reads_total` on `/metrics` over the same interval. Their ratio measures logical reads served per page. If `session_slow_disconnects_total` keeps growing, inspect proxy buffering and client processing speed. See [operations](../cloud/operations.md).
