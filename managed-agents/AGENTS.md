# AGENTS.md

Instructions for the Managed Agents platform in the Spring AI Alibaba repository.

- Work in `/Users/ken/saa/spring-ai-alibaba` on its current branch.
  Do not redirect edits to an AgentScope Java checkout or create a worktree unless requested.
- Preserve existing staged and unstaged changes. Do not commit or push without authorization.
- AgentScope Java core, Harness and extensions are binary Maven dependencies.
  Keep `agentscope.version` separate from this project's `revision`.
- Use `io.ma.managed` for owned Java packages and Maven coordinates, and `@ma` for npm packages.
  Keep the Go module aligned with the repository path. Preserve archived workflows.
  Do not rename binary SDK contracts, native metadata keys or real framework identifiers.
- Keep Control Plane, Agent Service and Tool Worker separately deployable. Within Agent Service, keep platform code and the embedded execution engine in separate Java packages.
  Preserve APIs, serialized state, event payloads, permission checks, Reactor
  cancellation and cleanup. Do not block reactive event-loop threads.
- Target Java 17. Prefer imports and simple class names. Keep diffs surgical.
  Preserve license headers. Add meaningful regression tests for behavior changes.
- Edit `managed-agents/control-plane/console/` source; do not hand-edit generated
  `managed-agents/control-plane/ui/` assets.
- Control Plane serves the console and public API on its public listener. Keep
  service credentials and internal routes on the private listener. The Java
  API client is built from `sdk/java/` at the repository root.
- Keep corresponding English and Chinese Service documentation aligned.
- Run Java checks from the repository root (one level above this directory) with `-T1`: `mvn -B -ntp -T1 clean verify`
  and `mvn -B -ntp -T1 spotless:check`.
- Go: `make build` and `make test` in `managed-agents/control-plane`.
  Frontend: `npm ci`, `npm test`, `npm run lint`, `npm run build` in
  `managed-agents/control-plane/console`. SDK/release checks are documented in README.md.
- Report the actual directory and branch, verification results and remaining gaps.
