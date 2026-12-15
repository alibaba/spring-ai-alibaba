# DeepSeek Harness → Managed Agents


English | [中文](README_zh.md)

Register a running [DeepSeek Harness](https://github.com/deepseek-ai/deepseek-harness) process with the Managed Agents control plane. DSH keeps its own loop and Web UI. This package is an out-of-tree Cordis plugin you add to an existing profile.

The package and Cordis bundle use `@ma/managed-agents-dsh`. The steps below build the plugin from source and use a local path. If your registry hosts a release, install it with `npm install @ma/managed-agents-dsh@<version>`.

## Quick start

A source checkout does **not** put `dsh` on your PATH. The official launcher is `pnpm dsh web` from the **`deepseek-harness` repository root** (see DSH's [Run from source](https://github.com/deepseek-ai/deepseek-harness#run-from-source)). The steps below assume that. `pnpm dsh` forwards arguments to the in-repo CLI and is equivalent to an installed `dsh`.

Set two paths and reuse them:

```bash
DSH_ROOT=/path/to/deepseek-harness
PLUGIN=/path/to/spring-ai-alibaba/managed-agents/control-plane/sdk/dsh
```

### 0. Confirm source DSH boots

First time from a source checkout, at the DSH repository root:

```bash
cd "$DSH_ROOT"
pnpm install
pnpm run build
pnpm dsh web
```

Default Web UI: http://127.0.0.1:3080. Chat once before continuing. `pnpm dsh web` is an alias for `--profile web`; replace `web` / `--profile web` if you use another profile.

If `pnpm install` / `pnpm run build` fails with leftover `refusing to replace user-owned core.hooksPath`: packages are already installed. The failure is only DSH's contributor Git-hook installer refusing to override your global `core.hooksPath` (for example a company AK-scan hook). pnpm 11 re-runs install before every `pnpm run …`, so leftover failure also blocks `build`. Do not change global `~/.gitconfig`. Let leftover succeed once in this repo, then build:

```bash
DSH_LEFTHOOK_ALLOW_HOOKS_PATH_OVERRIDE=1 pnpm install
pnpm run build
pnpm dsh web
```

That only switches this worktree to DSH leftover; other repos keep the global hook. To skip leftover without changing this repo's hooks, use `CI=true pnpm run build`.

### 1. Start the Managed Agents control plane

In a second terminal, from the Managed Agents repo (console login `admin` / `admin`):

```bash
cd /path/to/spring-ai-alibaba/managed-agents
scripts/dev-down.sh && MANAGED_AGENTS_REBUILD=1 scripts/dev-up.sh
```

| Surface | URL |
| --- | --- |
| Console / Dashboard | http://localhost:18080 |
| control-plane (registration target) | http://localhost:8081 |

`scripts/dev-up.sh` defaults `MANAGED_AGENTS_INTERNAL_TOKEN` to `local-dev-internal-token-at-least-32chars`. DSH must use **the same** token or registration is rejected.

### 2. Build the plugin, then add it from the DSH repo

Do not fork DSH. Build `dist/` in this package, then run `pnpm dsh plugin add` from the **DSH repository root** (relative paths are resolved against the directory you invoke from, not the profile).

```bash
cd "$PLUGIN"
npm install
npm run build

cd "$DSH_ROOT"
pnpm dsh plugin --profile web add "$PLUGIN"
pnpm dsh web --dump-config
```

The dump should include a `# == @ma/managed-agents-dsh` layer or an `id: controlplane` row.

### 3. Restart DSH with control-plane credentials

Stop the existing `pnpm dsh web`. Still in the **DSH repository root**, export the token and start as usual:

```bash
cd "$DSH_ROOT"
export MANAGED_AGENTS_INTERNAL_TOKEN=local-dev-internal-token-at-least-32chars
export CONTROL_PLANE_HTTP=http://localhost:8081
export CONTROL_PLANE_GRPC=localhost:15010
export CONTROL_PLANE_AGENT_NAME=deepseek-harness
# Optional: same path as control-plane CONTROL_PLANE_TRANSCRIPT_FS_ROOT so Operate can read history after DSH exits
# export CONTROL_PLANE_TRANSCRIPT_DIR=/tmp/controlplane-transcripts

pnpm dsh web
```

Logs should include:

```text
[controlplane] instrumented DeepSeek Harness as 'deepseek-harness' (contract :18091, control http://localhost:8081, agent-task=true)
[controlplane] registered <instanceId> at http://127.0.0.1:18091 with http://localhost:8081
```

Probe the contract port locally:

```bash
curl -s http://127.0.0.1:18091/agentscope/health
# {"status":"ok"}
```

Without `MANAGED_AGENTS_INTERNAL_TOKEN` the plugin still serves `/agentscope/*` but **does not** register, so the Dashboard stays empty.

### 4. Check the Dashboard

1. Open http://localhost:18080 and sign in as `admin` / `admin`.
2. **Dashboard**: a healthy instance named `deepseek-harness`.
3. Send a turn in the DSH Web UI (http://127.0.0.1:3080). Dashboard Sessions should move `idle` → `active` → `idle` and show token deltas.
4. For collaboration, create an Issue and start or assign an Orchestration Run to this Agent or a Team containing it. DSH receives a fenced `ExecutionAttemptCommand`, pulls the Issue discussion with its task-scoped token, and writes progress/result Comments and Artifacts.

Remove the plugin (from the DSH repository root):

```bash
cd "$DSH_ROOT"
pnpm dsh plugin --profile web remove @ma/managed-agents-dsh
```

### If you use npx instead of a source checkout

The official npm entry is `npx @deepseek-ai/dsh web`. That also does not install a global `dsh` unless you ran `npm i -g @deepseek-ai/dsh`. Replace every `pnpm dsh` above with `npx @deepseek-ai/dsh` and skip `cd "$DSH_ROOT"`, for example:

```bash
npx @deepseek-ai/dsh plugin --profile web add "$PLUGIN"
npx @deepseek-ai/dsh web --dump-config
npx @deepseek-ai/dsh web
```

## What it does

1. Serves `/agentscope/health`, `/info`, `/sessions` (pages of 500 with `truncated`/`hasMore`), context, messages, tasks, plan-mode, subagent-tasks, export-transcript, abort/terminate/compress, and inbound `POST .../messages`.
2. `POST /api/v1/dataplanes/register` plus heartbeats (`X-Managed-Agents-Internal-Token`). Contract write operations require the same token; task actions additionally use `X-Agent-Task-Token`.
3. Maps DSH `session/event` and `agent/status` onto contract snapshots (`active` / `idle` / `compressing`), including `systemPrompt`.
4. When a token is present, advertises `agent-task` and exposes Issue/Comment/AgentTask/Artifact tools to an isolated execution context.
5. Optional Runtime Protocol gRPC client (`CONTROL_PLANE_GRPC`, default `localhost:15010`) receives `ExecutionAttemptCommand` / `SessionCommand` and reports fenced `ExecutionAttemptReport` transitions. Connect failure is a warning only — the DSH loop keeps running. HTTP self-register stays on so the prober can still use `baseUrl`.
6. Optional transcript JSONL under `CONTROL_PLANE_TRANSCRIPT_DIR` (`{tenant}/{agent}/{session}/events/...jsonl`) for Operate after the process exits.

Compress: if the agent is `running`, `POST .../compress` returns **409** `{ hint: wait_idle }`. If `ctx.compaction.compactNow` is missing (typical of non-Web profiles), it returns **501**. The web profile has compaction.

## Configuration

Plugin `config` fields merge with environment variables. Non-empty plugin fields win. The quick start only needs the environment variables.

| Field | Environment | Default |
| --- | --- | --- |
| `controlHttp` | `CONTROL_PLANE_HTTP` / `MANAGED_AGENTS_CONTROL_URL` | `http://localhost:8081` |
| `internalToken` | `MANAGED_AGENTS_INTERNAL_TOKEN` / `CONTROL_PLANE_INTERNAL_TOKEN` | empty (serves contract, skips register) |
| `agentName` | `CONTROL_PLANE_AGENT_NAME` | `deepseek-harness` |
| `namespace` | `CONTROL_PLANE_NAMESPACE` | `default` |
| `instanceId` | `CONTROL_PLANE_INSTANCE_ID` / `HOSTNAME` | OS hostname |
| `contractHost` | `CONTROL_PLANE_CONTRACT_HOST` | `127.0.0.1` |
| `contractPort` | `CONTROL_PLANE_CONTRACT_PORT` | `18091` |
| `publicBaseUrl` | `CONTROL_PLANE_PUBLIC_BASE_URL` | `http://127.0.0.1:<boundPort>` |
| `startHttpRegister` | `CONTROL_PLANE_HTTP_REGISTER` | `true` |
| `controlGrpc` | `CONTROL_PLANE_GRPC` | `localhost:15010` (control-plane Runtime Protocol) |
| `startGrpc` | `CONTROL_PLANE_ENABLE_GRPC` | `true` when token is set |
| `enableTeamCoordination` | `CONTROL_PLANE_TEAM_COORDINATION` | `true` when token is set |
| `transcriptDir` | `CONTROL_PLANE_TRANSCRIPT_DIR` | empty (no JSONL writer) |

`control-plane` probes `publicBaseUrl` (or the derived localhost URL) for `/agentscope/info`. If DSH and control-plane are not on the same host, set `publicBaseUrl` to an address the control plane can reach.

Locally, point `CONTROL_PLANE_TRANSCRIPT_DIR` at the same directory as control-plane `CONTROL_PLANE_TRANSCRIPT_FS_ROOT` (or a shared Docker volume). Without a shared disk, Operate still falls back to live `message-query`.

## One-shot `--patch` overlay (no profile change)

To try without `plugin add`, use `--patch` the way DSH's own plugin tutorial does. The loader resolves bare package names from the **profile directory**, so do not put `@ma/managed-agents-dsh` in the overlay — use the **absolute path** to this package's build output.

After `npm run build`, write e.g. `$DSH_ROOT/controlplane.patch.yml`:

```yaml
- insert:
    - id: controlplane
      name: '/path/to/spring-ai-alibaba/managed-agents/control-plane/sdk/dsh/dist/index.js'
      config:
        controlHttp: http://localhost:8081
        contractPort: 18091
        agentName: deepseek-harness
        namespace: default
```

```bash
cd "$DSH_ROOT"
export MANAGED_AGENTS_INTERNAL_TOKEN=local-dev-internal-token-at-least-32chars
export CONTROL_PLANE_HTTP=http://localhost:8081
pnpm dsh web --patch "$DSH_ROOT/controlplane.patch.yml"
```

## Development

```bash
cd "$PLUGIN"
npm install
npm test
npm run build
```

## Public Agent Service client

Java Durable Sessions use the native client:

```ts
const managed = new ServiceClient(baseUrl, { apiKey, tenant, namespace }).managedSessions()
const session = await managed.createSession({ agent: { id: agentId, version: 1 }, environmentId }, 'create-001')
const run = await managed.submit(String(session.id), 'Review the project', 'run-001')
const snapshot = await managed.snapshot(String(session.id))
for await (const event of managed.stream(String(session.id), String(snapshot.cursor))) {
    // Apply successfully, then save event.cursor. Filter event.runId for one Run.
}
```

Mutations use `/v1/sessions/{id}/requests` with `{operation, payload}` and a stable idempotency key. Retry uncertain responses with the same key/body. `run`, `steer`, `inject`, `respond`, `cancel`, `resume`, `restore`, `fork`, `events` and `stream` expose Durable identities; `request` exposes platform operations. Use `steer`/`inject` only for an active Run; `respond` uses the public interaction ID. Restore requires `expectedPosition`. Expired SSE cursors require a fresh snapshot. Checkpoints must be settled; restoration does not reverse external effects. SSE resumes persisted events; sequences are strings and disconnect does not cancel execution.

Files use `request(session, "file.put", {name, mediaType, base64}, key)` (8 MiB decoded); file IDs are not accepted as model input. Artifacts, lifecycle and model-call budgets use the same request endpoint.

The parent `ServiceClient` uses product APIs for Teams, Workflows and External/Hosted Agents; this is a separate surface. `OrchestrationClient` manages their definitions. Keep worker bootstrap credentials separate from Application keys or user tokens. Read target capabilities before optional APIs.

JSON is bounded at 16 MiB, SSE events at 1 MiB, buffered content at 100 MiB; redirects are rejected.

[API reference](../../../docs/api-reference.en.md) · [Architecture](../../../docs/durable-reconstruction.en.md)
