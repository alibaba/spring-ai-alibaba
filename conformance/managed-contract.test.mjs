// Copyright 2024-2026 the original author or authors. Apache-2.0.
import test from "node:test";
import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import {
  ManagedAgentClient,
  ManagedSession,
} from "../sdk/agent/typescript/dist/index.js";
const read = (path) => readFileSync(new URL(path, import.meta.url), "utf8");
const baseline = JSON.parse(read("./managed-contract.json"));
const src = "../cloud-agents/";
const folder =
  src +
  "agent-service/src/main/java/io/ma/managed/server/agentservice/platform/";
const controller = read(folder + "ManagedSessionController.java");
const service = read(folder + "ManagedSessions.java");
const sdk = read(
  "../sdk/agent/java/src/main/java/io/ma/managed/client/ManagedSessionClient.java",
);
test("managed session routes and SDK entry points retain the published baseline", () => {
  const paths = [
    ...controller.matchAll(/@(Get|Post)Mapping\(\s*value\s*=\s*"([^"]+)"/g),
  ].map((m) => m[1].toUpperCase() + " " + m[2]);
  for (const [category, rows] of Object.entries(baseline)) {
    for (const [op, [ts, java]] of Object.entries(rows)) {
      if (category === "HTTP") assert.ok(paths.includes(op), op);
      else assert.ok(service.includes(JSON.stringify(op)), op);
      assert.equal(
        typeof (
          ManagedAgentClient.prototype[ts] ?? ManagedSession.prototype[ts]
        ),
        "function",
        op + " TS " + ts,
      );
      assert.ok(sdk.includes(" " + java + "("), op + " Java " + java);
    }
  }
});

test("platform and independent execution depend only on the shared ports", () => {
  const root = new URL(folder + "../", import.meta.url);
  for (const [directory, forbidden] of [
    [
      "platform/",
      /execution\.agentscope\.|\b(?:DurableRuntime|SessionBackend|TransactionalSessionBackend|RocketMqTurnScheduler|RocketMqRemoteExecutor)\b/,
    ],
    [
      "execution/",
      /execution\.agentscope\.|agentservice\.platform\.|\b(?:ManagedRuntimeClient|HttpExecutor)\b/,
    ],
  ]) {
    const dir = new URL(directory, root);
    const files = readdirSync(dir, { recursive: true }).filter((f) =>
      f.endsWith(".java"),
    );
    assert.ok(files.length);
    for (const file of files) {
      assert.doesNotMatch(
        readFileSync(new URL(file, dir), "utf8"),
        forbidden,
        file,
      );
    }
  }
});
