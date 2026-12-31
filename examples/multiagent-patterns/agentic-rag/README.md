# Agentic RAG Multi-Agent Pattern

An **Agentic RAG** example built with `StateGraph` and Spring AI Alibaba. Unlike a fixed
retrieval pipeline, the graph decides per question whether retrieval is needed and uses an
LLM quality gate to retry retrieval with a refined query when an answer is incomplete.

This example complements the fixed-pipeline RAG workflow in
[`../workflow`](../workflow): there, every question goes through
`rewrite → retrieve → ... → agent` exactly once; here, retrieval is conditional and
bounded-retry.

## Flow

```
START → classify ──direct──────────────────────────────────→ answer → END
             └──retrieval→ retrieve → answer → check ──done──→ END
                             ↑                │
                             └──── retry ─────┘
```

- **classify** (LLM): decides whether the question needs the product knowledge base.
  Conversational messages go straight to `answer`. Product questions, and any unexpected
  classifier output, route to `retrieve` so factual questions stay grounded.
- **retrieve** (deterministic): vector similarity search over an in-memory
  `SimpleVectorStore`. Documents are accumulated with an append-with-deduplication state
  strategy, so retries keep earlier evidence.
- **answer** (LLM): uses a grounded prompt for retrieval questions and a separate
  conversational prompt for direct replies. Grounded answers must come only from retrieved
  documents; if the context is insufficient the model says so instead of inventing facts.
- **check** (LLM quality gate): verifies that a retrieval-based answer is complete and
  supported. It can return `STATUS: RETRY` with a refined `QUERY`, which sends the graph back
  to `retrieve`.

Retries are capped by `agentic-rag.max-retries` (default `2`, i.e. up to 3 retrieval rounds).
`check` is skipped entirely for direct answers. The graph is compiled with an empty
`SaverConfig`, so each `run()` starts from fresh state and no checkpoints accumulate.

## Project layout

```
examples/multiagent-patterns/agentic-rag/
├── pom.xml
├── README.md
└── src/main/
    ├── java/com/alibaba/cloud/ai/examples/multiagents/agenticrag/
    │   ├── AgenticRagApplication.java
    │   ├── AgenticRagConfig.java          # vector store, graph, service, Studio entry agent
    │   ├── AgenticRagService.java
    │   ├── AgenticRagRunner.java          # four optional demo scenarios
    │   ├── AgenticRagState.java           # state keys and route constants
    │   ├── AgentStaticLoader.java         # registers "agentic_rag" for Studio
    │   ├── node/
    │   │   ├── ClassifyNode.java
    │   │   ├── RetrieveNode.java
    │   │   ├── AnswerNode.java
    │   │   └── CheckNode.java
    │   └── tools/AgenticRagTools.java     # answer_question tool for Studio
    └── resources/application.yml
```

## Configuration

| Property | Default | Description |
|----------|---------|-------------|
| `agentic-rag.max-retries` | `2` | Maximum retries requested by the quality gate; allows up to `max-retries + 1` retrieval rounds |
| `agentic-rag.top-k` | `5` | Documents returned per similarity search |
| `agentic-rag.runner.enabled` | `false` | Run the four demo scenarios on startup |

## Demo scenarios

Set `agentic-rag.runner.enabled=true` to run:

1. **Retrieval question** – plan pricing and API rate limits (one retrieval round).
2. **Conversational message** – greeting routed directly, zero retrieval rounds.
3. **Comparison question** – Starter vs. Pro plans (may trigger a second retrieval round).
4. **Unknown product fact** – on-premise GPU clusters, which are not in the knowledge base;
   the question still routes to retrieval and the grounded answer says the information is
   not in the documentation.

## Run

Set the `AI_DASHSCOPE_API_KEY` environment variable. Note that the in-memory vector store is
seeded at startup, which calls the DashScope embedding model; a valid API key and network
access are therefore required even when the demo runner is disabled.

```bash
AI_DASHSCOPE_API_KEY=your_key ./mvnw -f examples/multiagent-patterns/agentic-rag spring-boot:run \
  -Dspring-boot.run.arguments="--agentic-rag.runner.enabled=true"
```

Or run from the module directory:

```bash
cd examples/multiagent-patterns/agentic-rag
AI_DASHSCOPE_API_KEY=your_key ../../../mvnw spring-boot:run \
  -Dspring-boot.run.arguments="--agentic-rag.runner.enabled=true"
```

For Spring AI Alibaba Studio, start the application without the runner and select the
`agentic_rag` agent at `http://localhost:8080/chatui/index.html`.
