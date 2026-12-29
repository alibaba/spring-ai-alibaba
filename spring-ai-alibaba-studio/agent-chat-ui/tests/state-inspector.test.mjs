import assert from "node:assert/strict";
import test from "node:test";
import { build } from "esbuild";
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";

const { outputFiles } = await build({
  entryPoints: ["src/components/graph/StateInspector.tsx"],
  bundle: true,
  format: "esm",
  write: false,
  plugins: [
    {
      name: "state-inspector-test-context",
      setup(builder) {
        builder.onResolve({ filter: /^@\/providers\/GraphStream$/ }, () => ({
          path: "graph-stream",
          namespace: "test-context",
        }));
        builder.onLoad({ filter: /.*/, namespace: "test-context" }, () => ({
          contents:
            "export const useGraphStream = () => globalThis.testGraphStream;",
        }));
        // The component and the server renderer must use the same React instance.
        builder.onResolve({ filter: /^react$/ }, () => ({
          path: import.meta.resolve("react"),
          external: true,
        }));
      },
    },
  ],
});
const { StateInspector } = await import(
  `data:text/javascript;base64,${Buffer.from(outputFiles[0].contents).toString("base64")}`
);

function renderSnapshot(
  nodeState,
  selectedNodeIndex = 0,
  currentState = { laterValue: "new" },
) {
  globalThis.testGraphStream = {
    selectedNodeIndex,
    nodeOutputs: [
      { node: "start", state: nodeState },
      { node: "later", state: { laterValue: "new" } },
    ],
    currentState,
  };
  try {
    return renderToStaticMarkup(React.createElement(StateInspector));
  } finally {
    delete globalThis.testGraphStream;
  }
}

test("does not show later state for a selected node with an empty snapshot", () => {
  const html = renderSnapshot({});
  assert.match(html, /The state after start is empty/);
  assert.doesNotMatch(html, /laterValue/);
});

test("does not show later state for a selected node with no snapshot", () => {
  for (const state of [undefined, null]) {
    const html = renderSnapshot(state);
    assert.match(html, /No state snapshot was reported for start/);
    assert.doesNotMatch(html, /laterValue/);
  }
});

test("shows the selected node's own nonempty snapshot", () => {
  const html = renderSnapshot({ initialValue: "old" });
  assert.match(html, /State after start/);
  assert.match(html, /initialValue/);
  assert.doesNotMatch(html, /laterValue/);
});

test("shows the latest state when no node is selected", () => {
  const html = renderSnapshot({}, null);
  assert.match(html, /Current State/);
  assert.match(html, /laterValue/);
});

test("does not fall back to a timeline value when latest state is empty", () => {
  const html = renderSnapshot({}, null, {});
  assert.match(html, /The current state is empty/);
  assert.doesNotMatch(html, /laterValue/);
});
