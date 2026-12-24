# Native Java integrations

Build the CLI and App Server from the repository root with Node.js 22.19+, pnpm, JDK 17+ and Maven. Use the sample applications separately. Spring AI and AgentScope depend on different versions of the JSON Schema generator.

```bash
make install
pnpm build
mvn -T2 -f runtime/pom.xml -Pagentscope \
  -Dagentrt.test.cli="$PWD/clients/cli/dist/index.js" test
```

[Spring AI](spring-ai/src/main/java/com/alibaba/agentrt/ManagedExample.java) selects a named ChatClient and an @Tool Bean. An ordinary ChatClient in the same JVM remains direct. [AgentScope](agentscope/src/main/java/com/alibaba/agentrt/ManagedExample.java) submits a native user message, exports middleware state and restores two calls to a Toolkit method.

Both use [the same local launcher and approval flow](common/src/main/java/com/alibaba/agentrt/RecoveryExample.java). The tests run two separate JVMs against the same private SQLite directory. The first exits while waiting for approval. The second repeats the request ID, checks that no tool has run, approves the original calls, and verifies a single completed Turn. Deterministic providers make the recovery checks repeatable without credentials.

For an installed Codex CLI, run the [Java tool bridge](codex/src/main/java/com/alibaba/agentrt/CodexExample.java) with the local Responses fixture.

```bash
mvn -T2 -f runtime/pom.xml -Pagentscope -pl :example-codex -am \
  -Dagentrt.test.cli="$PWD/clients/cli/dist/index.js" \
  -Dagentrt.test.codex="$(command -v codex)" test
```

Java Hands declares one example tool. Runtime waits for approval before dispatching it. The Java host records intent and result locally. Use a persistent private database per deployment and implement `Tool.recover` for operations that can be verified by execution ID. Explicitly review approvals in real applications. The sample only auto-approves its own deterministic operation.
