# Deploying Managed Agents

Deploy Gateway, Control Plane (including Console), Agent Service, Durable Runtime, Agent Worker and Tool Worker separately. The local profile includes PostgreSQL 17, RocketMQ 5, schema jobs and a fixture model. Only Gateway exposes the platform API.

## Using a standalone Durable Runtime

For local development, `init` generates the platform signing key, both Worker tokens and the fixture model route in `local/.env.runtime`. The `build` command builds the platform and Runtime images together. The `up` command loads `runtime.yaml` under the `saa-independent` project by default. Keep the generated credentials private to this deployment.

For separate deployments, provision execution storage and Worker identities using the [Runtime guide](../../runtime/README.md).

1. Point Agent Service `MANAGED_AGENTS_RUNTIME_URL` at the session API. Set `MANAGED_AGENTS_RUNTIME_KEY` to the Runtime `SAA_PLATFORM_KEY`, at least 32 bytes.
2. Supply only model connection metadata through `MANAGED_DURABLE_MODEL_BINDINGS`. Use `runtime/tools/model-routes.mjs` to calculate route IDs. Agent Worker connects to the execution API via `SAA_URL`. Scope the token to the tenant, Harness and model routes. Only Agent Worker needs model credentials. The default Harness is `typescript`.
3. Point Tool Worker `MANAGED_AGENTS_RUNTIME_URL` at the execution API. Bind `MANAGED_AGENTS_RUNTIME_HANDS_TOKEN` to a `hands` identity with the target specified by `MANAGED_AGENTS_RUNTIME_HANDS`, default `managed-tools`. The pre-execution authorization check uses a separate `MANAGED_AGENTS_HANDS_TOKEN`.
4. A single Runtime can serve both APIs. When splitting the service, direct Agent Service to `SAA_MODE=session` and Workers to `SAA_MODE=worker`. Both deployments share one execution database. The base `compose.yaml` expects an external Runtime and configured Agent Worker.

### Choose a Harness per Agent

Choose Agent Harness under Behavior in the console or set `definition.harness` when creating or updating an Agent. New sessions use the published revision. Existing sessions retain the original binding. Inspect `executionResources.harness` in a session to check the selected pool. Omit the field to keep the previous selection or send an empty string to restore the deployment default.

Local `runtime.yaml` runs TypeScript and Pi pools in one Node Worker process. Set the default with `MANAGED_AGENTS_RUNTIME_HARNESS` and the enabled names with `MANAGED_AGENTS_RUNTIME_HARNESSES`. Match the Worker token's `harnesses` and `modelRoutes` to the deployed pools. Keep compatible Workers available for older sessions.

- TypeScript and Pi can share a Chat Completions model route. Launch both with `SAA_HARNESSES=typescript,pi node bin/agent-worker.mjs`. Use `SAA_HARNESS` for a single pool.
- Codex needs a separate `openai-responses` model binding, route and token. Enable `codex` and run `SAA_HARNESS=codex node bin/agent-worker.mjs` on a host with Codex installed. The platform still authorizes tools. The Node image excludes the Rust binary.
- Use the corresponding JVM Worker for Spring AI or AgentScope. A local App Server can expose the same signed session API with `SAA_PLATFORM_KEY`, `SAA_CONFIG`, Worker tokens and matching model routes.

See the [platform contract and failure boundaries](../../runtime/docs/architecture.md) for receipt checks and recovery.

## Change delivery and outage testing

Run schema migration and MQ initialization before upgrading. Existing installations need the NORMAL Topic `<namespace>-platform-changes` and consumer group `<namespace>-platform-projection`. Set matching `MANAGED_DURABLE_MQ_NAMESPACE`, `MANAGED_DURABLE_MQ_ENDPOINT` and internal signing key `MANAGED_AGENTS_INTERNAL_TOKEN` for Control Plane and Agent Service. Control Plane produces platform changes and Agent Service consumes them. Create the NORMAL topic `<namespace>-session-changes` and the consumer group `<namespace>-session-index` for the reverse path. Give Agent Service publish access and Control Plane consume access. Apply schema migrations through `0013_release_lookup` before starting the new services. Keep the original Vault key for encrypted execution material. Monitor undelivered `policy_change_outbox` rows in `cp` and `rt` and overdue renewals in `cp.policy_targets`.

Run `tools/managed-native.sh test-outage` only on an isolated local stack. It stops the entire Control Plane for more than 60 seconds, checks first use of an already published Agent, concurrent creation, idempotency, inference, approvals, stream replay, deferred memory writes and index catch-up, then restores it. Set `SAA_TEST_RESTART=1` to restart Agent Service while Control Plane is down. See [authorization and recovery boundaries](../docs/durable-reconstruction.en.md).

## Platform endpoint

Browsers, CLI, ACP and SDKs share `http://127.0.0.1:18080`. Compose publishes only Gateway. Use `GATEWAY_PORT` for new deployments. Existing deployments retain their original host port because `CONTROL_PLANE_PUBLIC_PORT` takes precedence when both are set. The Helm `-public` Service keeps its name and port and selects Gateway.

Gateway sends pages, `/api/**` and `/hooks/**` to `control-plane:8080` and forwards `/v1/sessions` and all its subpaths, including SSE, directly to `agent-service:8084`. Control Plane port `8081` and Agent Service port `9084` are private. Gateway blocks `/internal/**`, `/api/internal/**` and Worker endpoints. For upgrades, keep the project name, environment file and volumes. Update Control Plane and Gateway together to transfer the existing host port.

## Run the local platform in Spring AI Alibaba

Run these commands from the `spring-ai-alibaba` root. Install JDK 21, Maven, Go 1.26, Node.js 22 and Docker Compose v2. Extract the RocketMQ 5.5.1 binary distribution and adjust the paths. Skip the first command if Maven already has the matching AgentScope Java 2.1.0-SNAPSHOT dependencies.

```bash
make install
tools/managed-native.sh sdk "$HOME/agentscope-3/agentscope-java"
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh ps
tools/managed-native.sh sdk-info
```

Sign in to the [console](http://127.0.0.1:18080) as `admin` with `CONTROL_PLANE_BOOTSTRAP_PASSWORD` from `managed-agents/deploy/local/.env`. Running `init` again preserves credentials. Run `tools/managed-native.sh down` to stop the stack and retain the volumes.

This development profile uses a deterministic model (`default` and `fixture`), a test MCP server and a workspace in the Hands container. To exercise recovery with two clients, run the following commands.

```bash
(cd managed-agents/control-plane/console && npx playwright install chromium)
tools/managed-native.sh test
```

**The test creates resources and forcibly replaces the local Agent container. Run it on a dedicated stack.** Two browser contexts submit and approve a request. The test stops the Agent while Hands executes a tool, checks that the replacement resumes the same task with one tool write, then verifies Skill loading, MCP execution and artifact retrieval.

The [console](http://127.0.0.1:18080/) and [Personal Agent](http://127.0.0.1:18080/personal) share one frontend, deployment and sign-in. Existing `/personal.html` links still work. Run `tools/managed-native.sh cli --help` to see CLI options. Launch `tools/managed-native.sh acp` from an editor. Run `tools/managed-native.sh test-clients` to verify cross-client sessions in the personal namespace. This creates local test resources and conversations.

The `sdk` command records the source revision and SHA-256 of the selected AgentScope artifacts. With that manifest present, `build` checks the packaged jars before creating images. `sdk-info` verifies the running Agent Service and Tool Worker. Rebuild both services after updating the SDK.

Use `tools/managed-native.sh test-sharing` on a dedicated development stack to verify role separation, revocation and channel delivery with local fixtures. For paired DingTalk and Feishu direct chats see [shared sessions](../docs/api-reference.en.md#shared-sessions).

From the Spring AI Alibaba root, run `tools/managed-native.sh test-tasks` to verify parallel delegation, approvals, background reports and triggers. Use `SAA_TEST_RESTART=1` only in an isolated local stack. It recreates the Agent Service container during a pending approval.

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
python3 managed-agents/release/release.py images --version 2.1.0 \
  --repository registry.example.com/managed --platforms linux/arm64 --output /tmp/managed-images
```

Source image builds resolve AgentScope artifacts in the build container. If the artifacts are installed in the host Maven repository, build on the host and package the executable JARs. Run these commands from the repository root.

```sh
mvn -B -ntp -T1 clean verify
docker buildx build --platform linux/amd64 --load \
  -f managed-agents/docker/Dockerfile.plane \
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

Run `tools/managed-native.sh test-team` from the Spring AI Alibaba root using the local fixture stack. On a dedicated local stack, `SAA_TEST_TEAM_FAULTS=1 tools/managed-native.sh test-team` replaces the Agent Service and Hands containers, then simulates a lost acknowledgement and an undelivered write. No external account is required.

After installing dependencies and preparing the SDK and RocketMQ, use `tools/managed-native.sh release NEW_DIRECTORY` for a checked build or `tools/managed-native.sh bundle NEW_DIRECTORY` to package existing images. Use `./run.py verify` and `./run.py up` in the resulting directory on the same architecture. Docker Compose, Python 3, Bash and OpenSSL are required. The CLI and ACP use Node.js 22. The offline platform defaults to 127.0.0.1:18081. Protect the generated `local/.env`. Use `tools/managed-native.sh test-bundle /absolute/path` on the development host to verify a running distribution. Stop it with `./run.py down`. Preserve data volumes and verify storage compatibility before changing versions.
