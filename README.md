# [Spring AI Alibaba](https://java2ai.com)

[![License](https://img.shields.io/badge/license-Apache%202-4EB1BA.svg)](https://www.apache.org/licenses/LICENSE-2.0.html)
[![CI Status](https://github.com/alibaba/spring-ai-alibaba/actions/workflows/build-and-test.yml/badge.svg?branch=main)](https://github.com/alibaba/spring-ai-alibaba/actions/workflows/build-and-test.yml)
[![Maven Central](https://img.shields.io/maven-central/v/com.alibaba.cloud.ai/spring-ai-alibaba-bom?label=Maven%20Central)](https://central.sonatype.com/artifact/com.alibaba.cloud.ai/spring-ai-alibaba-bom)
[![gitleaks badge](https://img.shields.io/badge/protected%20by-gitleaks-blue)](https://github.com/gitleaks/gitleaks)

<html>
    <h3 align="center">
      A production-ready framework for building Agentic, Workflow, and Multi-agent applications.
    </h3>
    <h3 align="center">
      <a href="https://java2ai.com/en/docs/quick-start/">Getting Started</a>,
      <a href="https://java2ai.com/en/docs/frameworks/graph-core/quick-start/" target="_blank">Graph Core</a>,
      <a href="https://docs.spring.io/spring-ai/reference/index.html" target="_blank">Spring AI</a>,
      <a href="https://github.com/alibaba/spring-ai-alibaba/tree/main/examples" target="_blank">Examples</a>.
    </h3>
</html>

## Getting Started

- [Build your first agent](https://java2ai.com/en/docs/quick-start/) with ReactAgent, a model, and tools.
- [Build a graph workflow](https://java2ai.com/en/docs/frameworks/graph-core/quick-start/) with explicit state, nodes, and routing.
- [Choose versions and dependencies](https://java2ai.com/en/docs/versions/) for Spring AI Alibaba, Extensions, Spring AI, and Spring Boot.

## Spring AI Alibaba 2.1.0.1

This release uses Spring AI 2.1.0, Spring Boot 4.2.0, Spring AI Alibaba Extensions 2.1.0.1, MCP Java SDK 2.2.0, and Nacos 3.3.0. [Release notes](https://github.com/alibaba/spring-ai-alibaba/releases/tag/v2.1.0.1)

- Reduce checkpoint size by offloading selected state keys and loading their payloads on demand. Save incremental message changes and keep reconstructable, runtime-only values out of durable state.
- Managed checkpoints support PostgreSQL, MySQL/InnoDB, Oracle, MongoDB replica sets, Redis single primary, local files, and in-memory testing. Externalization, deltas, and untracked values are opt-in per key. Blob garbage collection starts in observation mode. Redis Cluster managed checkpoints are deferred.
- Preserve saved conversations, historical branches, and paused parallel tasks. Upgraded apps can read the previously released bare-state format. During a rolling upgrade, an existing store keeps writing in the old format until operators switch it to `checkpoint-v1`. Supported fresh stores use `checkpoint-v1` by default.
- Graph workflows add durable parallel execution, historical forks and subgraph state boundaries, typed streaming events, and pluggable document retrieval with a Bailian example.
- Agent Framework adds declarative and conditional tool approval, deferred tool discovery, structured output negotiation, model and context recovery, and scoped memory with versioned preferences.

[Large checkpoints](./docs/postgres-checkpoint-operations.md) · [Rolling upgrade and migration](https://github.com/spring-ai-alibaba/website/blob/main/docs/frameworks/graph-core/core/checkpoint-rolling-upgrade.md)

## Architecture

**Agent Framework** provides `ReactAgent` and built-in patterns for composing agents. It runs on **Graph Core**, which provides state management, checkpointing, and streaming.

Use Graph Core directly when the application needs to define its own control flow, such as conditional routing, parallel branches, or nested workflows.

## Core Features

- **Multi-agent orchestration** — Compose agents with sequential, parallel, routing, loop, and supervisor patterns. [Multi-agent guide](https://java2ai.com/en/docs/frameworks/agent-framework/advanced/multi-agent/)
- **Context engineering and memory** — Manage model context, reuse conversation history, and retrieve long-term memory. [Context engineering](https://java2ai.com/en/docs/frameworks/agent-framework/advanced/context-engineering/) · [Memory](https://java2ai.com/en/docs/frameworks/agent-framework/advanced/memory/)
- **RAG** — Retrieve evidence in agent or graph workflows. [RAG guide](https://java2ai.com/en/docs/frameworks/agent-framework/advanced/rag/) · [Bailian RAG example](./examples/bailian-rag)
- **Tool permissions and human approval** — By default, ReactAgent allows tool calls, including MCP tools. Configure a policy to deny calls or require approval. [Human-in-the-loop guide](https://java2ai.com/en/docs/frameworks/agent-framework/advanced/human-in-the-loop/) · [Permission defaults and configuration](./examples/documentation#tool-permissions)
- **Checkpoints and recovery** — Continue conversations and paused workflows, or inspect earlier state. [Checkpoint guide](https://java2ai.com/en/docs/frameworks/graph-core/core/persistence/)
- **Streaming** — Stream model output, tool progress, and workflow events. [Streaming guide](https://java2ai.com/en/docs/frameworks/graph-core/core/streaming/) · [Typed events](./docs/streaming-events.md)
- **Multimodal and voice agents** — Work with images and audio, or build a real-time voice agent. [Multimodal example](./examples/multimodal) · [Voice agent example](./examples/voice-agent)
- **A2A, models, and MCP** — Connect distributed agents with Nacos and integrate model providers and tools. [A2A](https://java2ai.com/en/docs/frameworks/agent-framework/advanced/a2a/) · [DashScope models](https://java2ai.com/en/integration/chatmodels/dashScope/) · [MCP client](https://java2ai.com/en/integration/mcps/mcp-client-boot-starter-docs/)

## Documentation

- [Framework overview](https://java2ai.com/en/docs/overview/)
- [Agent Framework tutorials](https://java2ai.com/en/docs/frameworks/agent-framework/tutorials/agents/)
- [Graph Engineering with Spring AI Alibaba](./docs/graph-engineering.md) and [Lightweight RepoOps](./docs/graph-engineering-repoops-lightweight.md)
- [Spring AI concepts](https://docs.spring.io/spring-ai/reference/concepts.html) and [Session Memory migration](https://docs.spring.io/spring-ai/reference/2.1-SNAPSHOT/upgrading/session-memory.html)

## Project Structure

This project consists of several core components:

* spring-ai-alibaba-agent-framework: A multi-agent framework designed for building intelligent agents with built-in context engineering best practices.
* spring-ai-alibaba-graph-core — The graph runtime for checkpointing, streaming, and stateful workflows. Use it directly for custom control flow.
* spring-boot-starters: Starters integrating Agent Framework with Nacos to provide A2A and dynamic config features.
* examples/graphengineering: Runnable Graph Engineering examples. The current RepoOps issue workflow shows how Spring AI Alibaba Graph owns state and routing while AgentScope Java implements specialist nodes.

The [DashScope starter](https://github.com/spring-ai-alibaba/spring-ai-extensions/tree/main/starters/spring-ai-alibaba-starter-dashscope) is maintained in Spring AI Extensions. The [chatbot example](./examples/chatbot/pom.xml) imports `spring-ai-alibaba-extensions-bom` to manage the version of `com.alibaba.cloud.ai:spring-ai-alibaba-starter-dashscope`.

## Spring AI Alibaba Ecosystem
 Repository | Description | ⭐
  --- | --- | ---
| [Spring AI Alibaba Graph](https://github.com/alibaba/spring-ai-alibaba/tree/main/spring-ai-alibaba-graph-core) | A low-level orchestration framework and runtime for building, managing, and deploying long-running, stateful agents. | ![GitHub Repo stars](https://img.shields.io/github/stars/alibaba/spring-ai-alibaba?style=for-the-badge&label=)
| [Spring AI Extensions](https://github.com/spring-ai-alibaba/spring-ai-extensions) | Extended implementations for Spring AI core concepts, including DashScopeChatModel, MCP registry, etc. |  ![GitHub Repo stars](https://img.shields.io/github/stars/spring-ai-alibaba/spring-ai-extensions?style=for-the-badge&label=)
| [Spring AI Alibaba Examples](https://github.com/spring-ai-alibaba/examples) | Spring AI Alibaba Examples. |  ![GitHub Repo stars](https://img.shields.io/github/stars/spring-ai-alibaba/examples?style=for-the-badge&label=)
| [JManus](https://github.com/spring-ai-alibaba/jmanus) | A Java implementation of Manus built with Spring AI Alibaba, currently used in many applications within Alibaba Group. | ![GitHub Repo stars](https://img.shields.io/github/stars/spring-ai-alibaba/jmanus?style=for-the-badge&label=)
| [DataAgent](https://github.com/spring-ai-alibaba/dataagent) | A natural language to SQL project based on Spring AI Alibaba, enabling you to query databases directly with natural language without writing complex SQL. | ![GitHub Repo stars](https://img.shields.io/github/stars/spring-ai-alibaba/dataagent?style=for-the-badge&label=)
| [DeepResearch](https://github.com/spring-ai-alibaba/deepresearch) | Deep research workflows built with Spring AI Alibaba Graph. | ![GitHub Repo stars](https://img.shields.io/github/stars/spring-ai-alibaba/deepresearch?style=for-the-badge&label=)

## Contact Us

* Dingtalk Group (钉钉群), search `182255021470` and join.

<img src="./docs/imgs/dingding-group.png" style="width: 260px; height: auto"/>

* WeChat Group (微信公众号), scan the QR code below and follow us.

<img src="./docs/imgs/wechat-account.jpg" style="width: 260px; height: auto"/>

## Resources
* [AI-Native Application Architecture White Paper](https://developer.aliyun.com/ebook/8479): Co-authored by 40 frontline engineers and endorsed by 15 industry experts, this 200,000+ word white paper is the first comprehensive guide dedicated to the full DevOps lifecycle of AI-native applications. It systematically breaks down core concepts and key challenges, offering practical problem-solving approaches and architectural insights.


## Star History

[View star history](https://www.star-history.com/#alibaba/spring-ai-alibaba&Date)

---

<p align="center">
    Made with ❤️ by the Spring AI Alibaba Team
</p>
