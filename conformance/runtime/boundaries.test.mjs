import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { test } from "node:test";
import ts from "typescript";

const root = new URL("../../runtime/core/src/", import.meta.url);

test("Durable Session uses the execution facade and owns client projections", () => {
  for (const area of ["shared", "session", "execution"]) {
    const dir = new URL(area + "/", root);
    for (const file of readdirSync(dir, { recursive: true })) {
      if (!file.endsWith(".ts")) continue;
      const url = new URL(file, dir);
      const source = readFileSync(url, "utf8");
      const name = area + "/" + file;
      for (const { fileName } of ts.preProcessFile(source).importedFiles) {
        if (!fileName.startsWith(".")) continue;
        const target = new URL(fileName, url).href;
        if (
          target.startsWith(dir.href) ||
          target.startsWith(new URL("shared/", root).href)
        )
          continue;
        assert.ok(
          area === "session" &&
            target === new URL("execution/index.js", root).href,
          name + " imports " + fileName,
        );
      }
      if (area !== "execution") {
        assert.doesNotMatch(
          source,
          /\bagentrt_(turns|jobs|calls|deadlines|checkpoints|steps|turn_routes|requirements|metering|attempts|operations)\b/i,
          name,
        );
      }
      if (area === "execution") {
        assert.doesNotMatch(source, /\bagentrt_(messages|events)\b/i, name);
      }
    }
  }
});
