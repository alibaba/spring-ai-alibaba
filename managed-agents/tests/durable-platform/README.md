# Durable platform process test

Run `mvn -B -ntp -T1 clean verify` first. Install `psycopg[binary]` and the dependencies from `managed-agents/control-plane/sdk/python/pyproject.toml`.
Use an isolated PostgreSQL instance and a RocketMQ 5 proxy with LiteTopic support. Run
`managed-agents/deploy/managed-mq-init.sh` with `MANAGED_DURABLE_MQ_NAMESPACE=managed-local`.
Use the same namespace for the fixture and broker.

```sh
DURABLE_TEST_PG_DSN='host=localhost port=5432 dbname=postgres user=postgres password=test' \
DURABLE_TEST_MQ_ENDPOINT='localhost:8081' python3 managed-agents/tests/durable-platform/run.py
```

The fixture creates a unique PostgreSQL schema, starts the packaged Agent Service and Tool Worker JVMs and a
local model/resource server, kills Agent Service after dispatch, restarts Hands after
execution, then restarts Agent Service. It asserts one shell side effect, two primary
model calls, a terminal successful Run and cursor replay.
It also verifies binary files, artifact publication/deletion, budgets, restore/fork,
Go/Python/DSH clients, archive/reactivate, and physical Sandbox cleanup after cancellation. The fixture holds any model response racing the Go cancellation until the client has requested cancellation. Build the DSH client with `npm run build` in
`control-plane/sdk/dsh` before running the fixture. The fixture reads the completed build jars directly; do not rebuild while it runs.
Logs and the isolated schema remain for inspection; all fixture JVMs are stopped in finally.
No real model or cloud Sandbox credentials are used.

Invalid initial event cursors must return HTTP 400/INVALID. The SDK stream tests separately
verify explicit resynchronization when a cursor expires after streaming has started.
