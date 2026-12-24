import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "node:http";
import { once } from "node:events";
import {
  openDatabase,
  moveObject,
  s3,
} from "../../../runtime/storage/dist/index.js";
import { DurableRuntime } from "../../../runtime/core/dist/index.js";
import { pg } from "./lab.mjs";

test("S3-compatible artifacts survive failed copy and restart, integrity check and purge", async (t) => {
  const objects = new Map();
  let fail = true;
  const server = createServer(async (req, res) => {
    if (
      !req.headers.authorization?.startsWith(
        "AWS4-HMAC-SHA256 Credential=local/",
      ) ||
      !req.url.startsWith("/bucket/")
    ) {
      res.writeHead(403);
      return res.end();
    }
    if (req.method === "PUT") {
      if (fail) {
        res.writeHead(503);
        return res.end();
      }
      const chunks = [];
      for await (const data of req) chunks.push(data);
      objects.set(req.url, Buffer.concat(chunks));
    } else if (req.method === "GET") return res.end(objects.get(req.url));
    else if (req.method === "DELETE") objects.delete(req.url);
    res.end();
  }).listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => {
    server.closeAllConnections();
    server.close();
  });
  const store = s3({
    AGENTRT_OBJECT_URL: "http://127.0.0.1:" + server.address().port + "/bucket",
    AGENTRT_ALLOW_HTTP_OBJECTS: "true",
    AGENTRT_OBJECT_ACCESS_KEY: "local",
    AGENTRT_OBJECT_SECRET_KEY: "testing",
  });
  let rt;
  t.after(async () => {
    if (rt) await rt.close();
  });
  const url = await pg(t);
  const actor = { tenant: "project", subject: "me", kind: "user" };
  const open = async () =>
    new DurableRuntime(
      await openDatabase(url),
      [
        {
          id: "default",
          harness: "spring-ai",
          version: "1",
          stateVersion: "1",
          instructions: "",
          tools: [],
        },
      ],
      15000,
      false,
      store,
    );
  rt = await open();
  const session = (op, body = {}) =>
    rt.call(actor, "session", op, { sessionId: "sample", ...body });
  await session("create");
  const base64 = Buffer.from("hello").toString("base64");
  const { artifactId } = await session("upload", {
    requestId: "abc",
    name: "sample.txt",
    base64,
  });
  await assert.rejects(moveObject(rt.db, store), /503/);
  assert.equal((await session("download", { artifactId })).base64, base64);
  fail = false;
  await moveObject(rt.db, store);
  await rt.close();
  rt = await open();
  assert.equal((await session("download", { artifactId })).base64, base64);
  assert.equal(objects.size, 1);
  objects.set([...objects.keys()][0], Buffer.from("bad"));
  await assert.rejects(session("download", { artifactId }), {
    code: "INTEGRITY",
  });
  await session("close", { requestId: "end" });
  await rt.call({ ...actor, kind: "admin" }, "admin", "purge", {
    sessionId: "sample",
  });
  assert.equal(objects.size, 1);
  await moveObject(rt.db, store);
  assert.equal(objects.size, 0);
});
