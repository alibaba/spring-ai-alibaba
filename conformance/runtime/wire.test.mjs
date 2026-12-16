import test from "node:test";
import { readFileSync } from "node:fs";
import assert from "node:assert/strict";
import { decode } from "../../runtime/protocol/dist/index.js";
for (const [ok, wire] of JSON.parse(
  readFileSync(new URL("./wire.json", import.meta.url), "utf8"),
)) {
  test(wire, () => {
    if (ok) assert.doesNotThrow(() => decode(wire));
    else assert.throws(() => decode(wire));
  });
}
