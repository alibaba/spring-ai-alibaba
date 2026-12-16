import { test } from "node:test";
import { readFileSync } from "node:fs";
import assert from "node:assert/strict";
import { defineProgram } from "../../sdk/adapter/typescript/dist/index.js";

test("direct program matches Java at every replay boundary", async () => {
  const work = JSON.parse(
    readFileSync(new URL("./program.json", import.meta.url)),
  );
  const { handle } = defineProgram({
    definition: work.definition,
    decode: (data) => data,
    *run(ctx) {
      ctx.state.visits = (ctx.state.visits ?? 0) + 1;
      ctx.publish({ op: "add", path: "/step", value: "lookup" });
      const lookup = yield* ctx.activity("query", "lookup", {
        item: ctx.input,
      });
      yield* ctx.sleep("delay", 1500);
      const task = ctx.controls[0].input;
      const answer = yield* ctx.wait("approval", "go", 2000);
      const child = yield* ctx.delegate("child", "helper", task);
      const result = yield* ctx.infer("summarize", {
        n: lookup.result,
        child: child.result,
        answer: answer.value,
      });
      return result.decision.text;
    },
  });
  const run = (w) => handle(w, new AbortController().signal, async () => {});
  const done = await run(work);
  assert.equal(done.text, "done");
  assert.equal(done.appState.visits, 1);
  assert.equal(done.stateChange, undefined);
  const changedPatch = structuredClone(work);
  changedPatch.program.frames[0].patch[0].value = "different";
  assert.equal((await run(changedPatch)).reason, "program_changed");
  const changed = structuredClone(work);
  changed.program.frames[0].command.calls[0].args.item = "changed";
  assert.equal((await run(changed)).reason, "program_changed");
  const frames = work.program.frames;
  while (frames.length) {
    const { label, command, controls, patch } = frames.pop();
    work.controls = controls;
    const result = await run(work);
    assert.deepEqual(result.stateChange?.patch, patch);
    assert.deepEqual(result.programStep, { index: frames.length, label });
    for (const key in command) assert.deepEqual(result[key], command[key]);
    if (command.kind === "prepare")
      assert.equal(result.continueAfterModel, true);
    assert.deepEqual(
      result.consumed,
      controls.map((c) => c.requestId),
    );
  }
});
