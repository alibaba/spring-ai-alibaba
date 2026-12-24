# Deploying Managed Agents

Deploy Gateway, Control Plane (including Console), Agent Service, Durable Runtime, Agent Worker and Tool Worker separately. The local profile includes PostgreSQL 17, RocketMQ 5, schema jobs and a fixture model. Only Gateway exposes the platform API.

![Cloud services and deployment boundaries](../../docs/assets/cloud.svg)

## Using a standalone Durable Runtime

For local development, `init` generates the platform signing key, both Worker tokens and the fixture model route in `local/.env.runtime`. The `build` command builds the platform and Runtime images together. The `up` command loads `runtime.yaml` under the `agentrt-independent` project by default. Keep the generated credentials private to this deployment.

For separate deployments, provision execution storage and Worker identities using the [Runtime guide](../../runtime/README.md).

1. Point Agent Service `MANAGED_AGENTS_RUNTIME_URL` at the session API. Set `MANAGED_AGENTS_RUNTIME_KEY` to the Runtime `AGENTRT_PLATFORM_KEY`, at least 32 bytes.
2. Supply only model connection metadata through `MANAGED_DURABLE_MODEL_BINDINGS`. Use `tools/runtime/model-routes.mjs` to calculate route IDs. Agent Worker connects to the execution API via `AGENTRT_URL`. Scope the token to the tenant, Harness and model routes. Only Agent Worker needs model credentials. The managed Harness is `pi`.
3. Point Tool Worker `MANAGED_AGENTS_RUNTIME_URL` at the execution API. Bind `MANAGED_AGENTS_RUNTIME_HANDS_TOKEN` to a `hands` identity with the target specified by `MANAGED_AGENTS_RUNTIME_HANDS`, default `managed-tools`. The pre-execution authorization check uses a separate `MANAGED_AGENTS_HANDS_TOKEN`.
4. A single Runtime can serve both APIs. When splitting the service, direct Agent Service to `AGENTRT_MODE=session` and Workers to `AGENTRT_MODE=worker`. Both deployments share one execution database. The base `compose.yaml` expects an external Runtime and configured Agent Worker.

### Cloud dispatch

Set `AGENTRT_DISPATCH_CONCURRENCY` to cap in-flight publishes per replica. For optional `AGENTRT_ADMIN_TOKEN` and `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` settings, see [runtime operations](../../docs/en/cloud/operations.md).

`runtime.yaml` enables dispatch inside the Runtime. The Runtime publishes transactional outbox entries and consumes Hands observations. The Runtime and Pi connect directly through the RocketMQ Node.js SDK. Hands uses the Java SDK. Claims, renewals, authorization and commits still use the execution API. See [RocketMQ routing and recovery](../docs/cloud-rocketmq.en.md).

For an external Runtime, set `AGENTRT_DISPATCH=rocketmq` on every replica that writes state. Add `"dispatch":"rocketmq"` to both managed `worker` and `hands` identities. Leave the dispatch field unset on separate external HTTP credentials. Use one MQ namespace per deployment.

- **Pi** uses the `node-worker` image containing the broker client. Supply `AGENTRT_ROCKETMQ`, `AGENTRT_URL`, `AGENTRT_TOKEN` and the model connection in its own Secret.
- **Hands** uses `MANAGED_DURABLE_MQ_ENDPOINT`, `MANAGED_AGENTS_RUNTIME_URL` and `MANAGED_AGENTS_RUNTIME_HANDS_TOKEN`. If you change the default `managed-tools` target, also set `AGENTRT_HANDS_TARGET` on the Runtime.
- **Runtime** dispatches in `all` and `worker` modes. Session-only replicas write outbox entries. Match `AGENTRT_ROCKETMQ`, `AGENTRT_MQ_NAMESPACE` and `AGENTRT_ROCKETMQ_TLS` with Pi. Bind one tenant and Harness per namespace. The Runtime decrypts updates with the managed Hands token for the target. Drain in-flight observations before rotating it.
- **Helm** expects an external Runtime with dispatch enabled. Configure the prefix and TLS with `durable.mqNamespace` and `durable.mqTls`. Use `AGENTRT_MQ_ACCESS_KEY` and `AGENTRT_MQ_SECRET_KEY` for Pi and the Runtime, and `MANAGED_DURABLE_MQ_ACCESS_KEY` and `MANAGED_DURABLE_MQ_SECRET_KEY` for Hands.

### Managed Pi and scaling

The platform pins Pi 1.10.0 when publishing an Agent. Inspect the binding in Console under Behavior or in session `executionResources`. Publishers configure business models, tools and resources. Agent Service uses Chat Completions model routes. Both `MANAGED_AGENTS_RUNTIME_HARNESS` and `MANAGED_AGENTS_RUNTIME_HARNESSES` must be `pi` if set.

Compose starts two identical replicas. Run `tools/managed-native.sh up -d --scale agent-worker=3` to scale out. Worker startup checks the bundled Pi SDK version. Scope each Runtime Worker token to `harnesses: ["pi"]`, its tenant and model routes. Runtime and the platform continue to handle tool dispatch and approvals.

Helm expects external Runtime and Workers by default. To deploy Workers in the chart, configure `piWorker.enabled=true`, `piWorker.image`, `piWorker.existingSecret` and `piWorker.replicas`. Provide `AGENTRT_URL`, `AGENTRT_TOKEN`, `AGENTRT_MODEL`, `OPENAI_BASE_URL` and `OPENAI_API_KEY` in a dedicated Secret. Use the project's Node Worker image with the entry point at `/srv/agent-worker.mjs`. Standalone Runtime deployments can still integrate other Harnesses.

### Readiness and upgrades

1. Publish a probe Agent with only read-only `read_resource` access. Publish a `review` Skill with a unique, non-sensitive marker on the last line. From the repository root, set `AGENTRT_URL`, `AGENTRT_TOKEN`, `AGENTRT_PROBE_AGENT` and `AGENTRT_PROBE_MARKER`, then run `tools/managed-native.sh check-pi`. Set `AGENTRT_TENANT` and `AGENTRT_NAMESPACE` for a non-personal space. This checks two successful model calls, tool completion and the final answer. It archives the probe session on success. Inference incurs costs. Use this check on deployment and keep container liveness probes free of model calls.
2. After a local build, run `tools/managed-native.sh test-pi` to exercise failover between two replicas and tool recovery in an isolated Compose project. Set `AGENTRT_TEST_SUITE=1` to include client and control-plane outage checks. Explicitly run `tools/managed-native.sh test-pi-live` with `DASHSCOPE_API_KEY` for a live qwen4-max check. The test removes its own containers and volumes on exit.
3. Before upgrading, back up both stores and inventory existing bindings and all running, queued or waiting work. Keep compatible images, tokens and model routes for older sessions. Only current Pi sessions accept new work. Existing admissions, receipts and approvals can finish on the original engine. Reuse request IDs for reconciliation. Preserve old checkpoints. To continue working, republish the Agent and open a new session.
4. Stop legacy Workers and revoke their credentials when pending Turns, approvals and unverified tools reach zero. On rollback, pause admissions, preserve both stores and keep compatible Workers for every in-flight revision. Prevent older builds from reading incompatible checkpoints. See the [platform integration contract](../../docs/runtime/architecture.md).

Run `psql -X -v ON_ERROR_STOP=1 -f pi-drain.sql` as a read-only user on the Runtime database. Inspect the `draining` rows by tenant and revision. Sessions may remain, but `active_turns`, `approvals`, `in_flight_tools` and `unknown_results` must all be zero. This report only includes managed Runtime sessions. Reconcile commands accepted by the platform but not yet forwarded separately. Use distinct Worker subjects. Call `admin/drain` on the old subject only when it no longer needs to claim work for recovery. If incompatible Pi versions cannot be isolated by capability or route, drain old work before rolling out the new Workers.

### Admission control and rollback

Start the upgraded Runtime before Agent Service. It creates the shared task counter and membership tables (`agentrt_task_budgets`, `agentrt_task_members`) at startup. Verify both tables exist on the execution database. Older in-flight tasks keep their original accounting semantics. Drain teams using a shared budget before rolling Runtime back to a version without counter support.

From the repository root, check the resolved local configuration and drain existing work in the local Compose stack. The check verifies the managed tenant's Worker identities, Pi-only Harness, replica count, model routes, Hands target and separation of credentials. It prints counts only.

```sh
tools/managed-native.sh check-pi-config
MANAGED_AGENTS_RUNTIME_ADMISSION=drain tools/managed-native.sh up -d --wait --no-deps agent-service
tools/managed-native.sh drain-status --local
```

This setting applies when each Agent Service replica starts. Wait for every replica to finish restarting. Fresh sessions and Turns now receive HTTP 503. Existing work, status reads, approvals and retries under accepted request IDs can continue. After verification restore admission with `MANAGED_AGENTS_RUNTIME_ADMISSION=active tools/managed-native.sh up -d --wait --no-deps agent-service`.

For an equivalent Compose deployment pipe `docker compose ... config --format json` into `tools/managed-native.sh check-pi-config --stdin` without logging the rendered configuration. For Helm use the installed chart and reviewed values including pinned image references. Point `PGHOST`, `PGPORT`, `PGDATABASE` and `PGUSER` at the Runtime store with read-only credentials from a password file. The commands below apply to releases supporting admission control.

```sh
helm upgrade "$RELEASE" "$CURRENT_CHART" -n "$NS" -f "$CURRENT_VALUES" --set managedAdmission=drain --wait
tools/managed-native.sh drain-status
```

Keep the current release draining until all affected rows have zero outstanding work and all forwarded submissions are accounted for. Do this for **current** rows as well when rolling back. Install the candidate chart and values with the same drain flag and run the inventory again. Validate the model route with a separate probe tenant on an isolated active deployment. To accept work repeat the upgrade with the candidate chart and `managedAdmission=active`. A failed validation calls for the last compatible chart, pinned images and values with `managedAdmission=drain`; reactivate only after verifying storage and checkpoint compatibility. When upgrading from a version without a drain switch, block new submissions upstream first and keep receipts and approvals reachable. Never remove the data volumes or overwrite a newer checkpoint.

## Change delivery and outage testing

Run schema migration and MQ initialization before upgrading. Existing installations need the NORMAL Topic `<namespace>-platform-changes` and consumer group `<namespace>-platform-projection`. Set matching `MANAGED_DURABLE_MQ_NAMESPACE`, `MANAGED_DURABLE_MQ_ENDPOINT` and internal signing key `MANAGED_AGENTS_INTERNAL_TOKEN` for Control Plane and Agent Service. Control Plane produces platform changes and Agent Service consumes them. Create the NORMAL topic `<namespace>-session-changes` and the consumer group `<namespace>-session-index` for the reverse path. Give Agent Service publish access and Control Plane consume access. Apply schema migrations through `0013_release_lookup` before starting the new services. Keep the original Vault key for encrypted execution material. Monitor undelivered `policy_change_outbox` rows in `cp` and `rt` and overdue renewals in `cp.policy_targets`.

Run `tools/managed-native.sh test-outage` only on an isolated local stack. It stops the entire Control Plane for more than 60 seconds, checks first use of an already published Agent, concurrent creation, idempotency, inference, approvals, stream replay, deferred memory writes and index catch-up, then restores it. Set `AGENTRT_TEST_RESTART=1` to restart Agent Service while Control Plane is down. See [authorization and recovery boundaries](../docs/durable-reconstruction.en.md).

## Platform endpoint

Browsers, CLI, ACP and SDKs share `http://127.0.0.1:18080`. Compose publishes only Gateway. Use `GATEWAY_PORT` for new deployments. Existing deployments retain their original host port because `CONTROL_PLANE_PUBLIC_PORT` takes precedence when both are set. The Helm `-public` Service keeps its name and port and selects Gateway.

Gateway sends pages, `/api/**` and `/hooks/**` to `control-plane:8080` and forwards `/v1/sessions` and all its subpaths, including SSE, directly to `agent-service:8084`. Control Plane port `8081` and Agent Service port `9084` are private. Gateway blocks `/internal/**`, `/api/internal/**` and Worker endpoints. For upgrades, keep the project name, environment file and volumes. Update Control Plane and Gateway together to transfer the existing host port.

## Run the local platform in Agent Runtime

Run these commands from the Agent Runtime repository root. Install JDK 21, Maven, Go 1.26, Node.js 22 and Docker Compose v2. Extract the RocketMQ 5.5.1 binary distribution and adjust the paths. Skip the first command if Maven already has the matching AgentScope Java 2.1.0-SNAPSHOT dependencies.

```bash
make install
tools/managed-native.sh sdk "$HOME/agentscope-3/agentscope-java"
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh ps
tools/managed-native.sh sdk-info
```

Sign in to the [console](http://127.0.0.1:18080) as `admin` with `CONTROL_PLANE_BOOTSTRAP_PASSWORD` from `cloud-agents/deploy/local/.env`. Running `init` again preserves credentials. Run `tools/managed-native.sh down` to stop the stack and retain the volumes.

This development profile uses a deterministic model (`default` and `fixture`), a test MCP server and a workspace in the Hands container. To exercise recovery with two clients, run the following commands.

```bash
(cd cloud-agents/control-plane/console && npx playwright install chromium)
tools/managed-native.sh test
```

**The test creates resources and forcibly replaces the local Agent container. Run it on a dedicated stack.** Two browser contexts submit and approve a request. The test stops the Agent while Hands executes a tool, checks that the replacement resumes the same task with one tool write, then verifies Skill loading, MCP execution and artifact retrieval.

The [console](http://127.0.0.1:18080/) and [personal workspace](http://127.0.0.1:18080/personal) share one frontend, deployment and sign-in. Existing `/personal.html` links still work. Run `tools/managed-native.sh cli --help` to see CLI options. Launch `tools/managed-native.sh acp` from an editor. Run `tools/managed-native.sh test-clients` to verify cross-client sessions in the personal namespace. This creates local test resources and conversations.

The `sdk` command records the source revision and SHA-256 of the selected AgentScope artifacts. With that manifest present, `build` checks the packaged jars before creating images. `sdk-info` verifies the running Agent Service and Tool Worker. Rebuild both services after updating the SDK.

Use `tools/managed-native.sh test-sharing` on a dedicated development stack to verify role separation, revocation and channel delivery with local fixtures. For paired DingTalk and Feishu direct chats see [shared sessions](../docs/api-reference.en.md#shared-sessions).

From the Agent Runtime root, run `tools/managed-native.sh test-tasks` to verify parallel delegation, approvals, background reports and triggers. Use `AGENTRT_TEST_RESTART=1` only in an isolated local stack. It recreates the Agent Service container during a pending approval.

## General deployment settings

Each Agent Service and Hands replica uses its own pool for Durable PostgreSQL. Set `MANAGED_DURABLE_JDBC_POOL_MAX_SIZE` to cap connections per replica, with defaults of 32 for Agent Service and 64 for Hands. Set `MANAGED_DURABLE_JDBC_POOL_ACQUIRE_TIMEOUT_MS` to bound the wait for a connection. The default is 15000 ms and the minimum is 250 ms. Budget database connections by multiplying each component's cap by its replica count and allowing for Control Plane and administrative connections.

`MANAGED_DURABLE_JDBC_SOCKET_TIMEOUT_SECONDS` bounds how long a borrowed connection waits for a PostgreSQL response. `MANAGED_DURABLE_JDBC_IDLE_TRANSACTION_TIMEOUT_SECONDS` bounds how long PostgreSQL holds an idle transaction. Both default to 10 seconds. Set either to `0` to disable that timeout.

Size the Agent Worker pool for model concurrency. Agent Service API capacity and Tool Worker execution capacity scale independently.

Compose shares one database account for development. Production uses separate database roles for migration, control, service and hands. Supply model credentials only to Agent Worker. init-env.sh preserves existing credentials, and start/stop scripts do not reset databases or volumes.

```sh
# From deploy/; credentials are generated once and preserved on subsequent calls.
./init-env.sh 2.1.0 registry.example.com/managed
# Fill .env: MQ gRPC endpoint, Runtime URL and model bindings, environment provider.
docker compose --env-file .env up -d --wait
```

```sh
# From repository root; build images without pushing (choose one local platform).
python3 cloud-agents/release/release.py images --version 2.1.0 \
  --repository registry.example.com/managed --platforms linux/arm64 --output /tmp/managed-images
```

Source image builds resolve AgentScope artifacts in the build container. If the artifacts are installed in the host Maven repository, build on the host and package the executable JARs. Run these commands from the repository root.

```sh
mvn -B -ntp -T1 clean verify
docker buildx build --platform linux/amd64 --load \
  -f cloud-agents/docker/Dockerfile.plane \
  --build-arg JAR_FILE=agent-service/target/managed-agents-agent-service-2.1.0-SNAPSHOT-exec.jar \
  -t registry.example.com/managed/managed-agents-agent-service:2.1.0 managed-agents
```

Set `JAR_FILE` to each component's executable JAR. Build Control Plane from source with `Dockerfile.control` or package the Linux executable and compiled console with `Dockerfile.go-plane`.

Example model alias catalog

```json
{"default":{"provider":"openai","id":"MODEL_ID","api":"openai-completions","credentialEnv":"MANAGED_MODEL_API_KEY"}}
```

| Role | Ports | Credentials |
| --- | --- | --- |
| Gateway | 18080 public | none |
| Control Plane + Console | 8080 management, 8081 internal | cp/rt DB, signing key, internal token, Vault key, RocketMQ producer |
| Agent Service | 8084 session API, 9084 tool callbacks | platform DB, ObjectStore, MQ, Runtime signing key, internal tokens |
| Durable Runtime | 8100 internal | execution DB, platform signing key, Worker identities |
| Agent Worker | outbound | worker token, model credentials |
| Tool Worker | 8085 health | tool ledger, ObjectStore, Hands and Runtime tokens, Vault key, Sandbox credentials |

Expose internal APIs only within a trusted service network; configure production TLS/network isolation. Object adapters are database/file/s3/oss; Agent Service and Hands must share the object store. Helm durable.objects=file mounts one shared RWX object volume into both roles. Control-plane workspaces/artifacts require RWX. Explicitly enabled development local Sandboxes use a shared sandbox volume; cloud environments do not. Set `strategy.type=Recreate` for a single replica that uses a pre-provisioned RWO disk. The Hands image includes Python 3 for the local Sandbox.

Create private role Secrets from the corresponding .env.example files. Do not inject an all-role credential Secret into every workload. Run schema.only=true jobs first, apply postgres-roles.sh as schema owner, then start workloads. The script requires psql 17 and reads passwords from the environment. Workloads do not create tables. postgres-init.sql creates initial schemas. There is no compatibility path for old portal/dp/ma runtime schemas or execution topics; use a new runtime database.

Keep database/object data, Sandbox identity records and the original Vault key together. Hands keeps tracking tools during Agent Service restarts. The new instance resumes pending work from durable records. Session deletion waits for cancellation before Sandbox cleanup; evidence and object records remain.

`durable.mqNamespace` selects the Helm topology prefix. Use `managed-mq-init.sh` for self-managed RocketMQ. For Alibaba Cloud RocketMQ, verify LiteTopic and wildcard consumption on the instance before deploying Durable.

[MQ](../docs/cloud-rocketmq.en.md) · [Architecture](../docs/durable-reconstruction.en.md)

## Team verification and offline installation

Run `tools/managed-native.sh test-team` from the Agent Runtime root using the local fixture stack. On a dedicated local stack, `AGENTRT_TEST_TEAM_FAULTS=1 tools/managed-native.sh test-team` replaces the Agent Service and Hands containers, then simulates a lost acknowledgement and an undelivered write. No external account is required.

After installing dependencies and preparing the SDK and RocketMQ, use `tools/managed-native.sh release NEW_DIRECTORY` for a checked build or `tools/managed-native.sh bundle NEW_DIRECTORY` to package existing images. Use `./run.py verify` and `./run.py up` in the resulting directory on the same architecture. Docker Compose, Python 3, Bash and OpenSSL are required. The CLI and ACP use Node.js 22. The CLI ships with the dependencies for device-side Pi inference. Copy the entire `cli/` directory with its symbolic links intact to a device on the same OS and architecture. The device can run without pnpm. Pairing, tool execution and inference still require access to the corresponding services. The offline platform defaults to 127.0.0.1:18081. Protect the generated `local/.env`. Use `tools/managed-native.sh test-bundle /absolute/path` on the development host to verify a running distribution. Stop it with `./run.py down`. Preserve data volumes and verify storage compatibility before changing versions.
