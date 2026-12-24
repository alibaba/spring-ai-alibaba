# Cloud Agents (Managed Agents)

The [shared clients](../README.md#客户端与-sdk) connect through the Gateway. Open `/chat.html` for the same Web Chat served by the local App Server, or `/personal` for additional personal and team features.

Cloud Agents manages publishing, resources, permissions and sessions. Identical Pi replicas claim work from Durable Runtime. Publishers configure models, instructions, skills, tools and permissions. The platform supplies the Harness.

[Gateway](gateway/) provides one endpoint for all clients. It routes the console, management APIs and webhooks to Control Plane and sends `/v1/sessions` and its subpaths, including SSE, directly to Agent Service. The [frontend](control-plane/console/) is built into the same Go service image. Applications can connect through the [Java SDK](../sdk/agent/java/README.md) or the [TypeScript SDK](../sdk/agent/typescript/).

Agent Service owns Session creation, lifecycle, Turns and event delivery. For an already authenticated owner, the first Session can start while Control Plane is down if the Agent version and its grants are already available locally. The management index catches up through RocketMQ. See [Session ownership](docs/durable-reconstruction.en.md#session-ownership).

The [console](http://127.0.0.1:18080/) and [Personal Agent](http://127.0.0.1:18080/personal) share one frontend, deployment and sign-in. Existing `/personal.html` links still work.

- [Architecture and supported scope](docs/durable-reconstruction.en.md)
- [API quickstart](docs/api-quickstart.en.md)
- [API reference](docs/api-reference.en.md)
- [Deployment](deploy/README.en.md)

Agent Service keeps business logic in `platform` and signed Runtime calls and projections in `execution.remote`. Agent Worker runs managed Pi. Tool Worker claims tool calls from Runtime. RocketMQ delivers authorization, resource and session index changes.

## Package names and upgrades

Java modules use `io.ma.managed` as their Maven group and package prefix. The console and DSH plugin use the `@ma` npm scope. Rebuild Java clients with the new coordinates and imports. If you collect timing data with JFR, update your event filters to `io.ma.ManagedStage` and `io.ma.GatewaySessionRoute`.

The optional Kubernetes operator uses `managed.ma.internal/v1alpha1`. Before switching API groups, export existing custom resources and plan a controlled migration of resource references, labels, and finalizers. Installing the new CRDs does not migrate existing resources. Keep the original CRDs until the migration has been verified.
