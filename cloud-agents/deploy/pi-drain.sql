-- Run against the Runtime PostgreSQL database, not the control plane.
-- The grant distinguishes platform-owned sessions from self-hosted sessions.
-- Only aggregate metadata is returned. An empty live queue does not by itself
-- prove that the platform has finished forwarding accepted submissions.
WITH bindings AS (
    SELECT h.tenant, h.sid, h.tid, h.payload::jsonb -> 'definition' AS def
    FROM agentrt_threads h
    JOIN agentrt_sessions s USING (tenant, sid)
    WHERE s.payload::jsonb ? 'grant'
), calls AS (
    SELECT tenant, sid, turn_id,
           count(*) FILTER (WHERE status = 'approval') AS approvals,
           count(*) FILTER (WHERE status IN ('pending', 'running')) AS in_flight_tools,
           count(*) FILTER (WHERE status = 'unknown') AS unknown_results
    FROM agentrt_calls
    WHERE status NOT IN ('succeeded', 'failed', 'canceled')
    GROUP BY tenant, sid, turn_id
), inventory AS (
    SELECT b.tenant, b.sid,
           b.def ->> 'id' AS agent,
           b.def ->> 'version' AS definition_version,
           b.def ->> 'harness' AS harness,
           b.def ->> 'stateVersion' AS state_version,
           b.def #>> '{metadata,harnessVersion}' AS sdk_version,
           t.active, c.approvals, c.in_flight_tools, c.unknown_results
    FROM bindings b
    LEFT JOIN agentrt_turns t USING (tenant, sid, tid)
    LEFT JOIN calls c USING (tenant, sid, turn_id)
)
SELECT tenant, agent, definition_version, harness, state_version,
       coalesce(sdk_version, 'unversioned') AS sdk_version,
       CASE WHEN harness = 'pi' AND sdk_version = '1.10.0' AND state_version = '1'
            THEN 'current' ELSE 'draining' END AS admission,
       count(DISTINCT sid) AS sessions,
       count(*) FILTER (WHERE active = 1) AS active_turns,
       coalesce(sum(approvals), 0) AS approvals,
       coalesce(sum(in_flight_tools), 0) AS in_flight_tools,
       coalesce(sum(unknown_results), 0) AS unknown_results
FROM inventory
GROUP BY tenant, agent, definition_version, harness, state_version, sdk_version
ORDER BY tenant, agent, definition_version, harness, state_version, sdk_version;
