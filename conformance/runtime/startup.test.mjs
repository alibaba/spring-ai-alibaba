import { test } from "node:test";
import assert from "node:assert/strict";
import { openAtStartup } from "../../runtime/server/dist/startup.js";
import { WriterUnavailable } from "../../runtime/storage/dist/index.js";

test("cold PostgreSQL startup retries the observed pg-pool timeout with a bounded backoff", async () => {
  const delays = [];
  const db = {};
  const timeout = new Error("Connection terminated due to connection timeout");
  const sleep = async (ms) => {
    delays.push(ms);
  };
  const fail = async () => {
    throw timeout;
  };
  await assert.rejects(openAtStartup("postgres://db", fail, sleep), timeout);
  assert.deepEqual(delays, [500, 1000, 2000, 4000]);
  let tries = 0;
  assert.equal(
    await openAtStartup(
      "postgresql://db",
      async () => {
        if (++tries === 1)
          throw Object.assign(new Error("starting"), { code: "57P03" });
        if (tries === 2) throw new WriterUnavailable();
        return db;
      },
      sleep,
    ),
    db,
  );
  assert.equal(tries, 3);
});

test("bad credentials, schema errors and non-Postgres stores never retry", async () => {
  for (const [url, code] of [
    ["postgres://db", "28P01"],
    ["postgresql://db", "42P01"],
    [":memory:", "ECONNRESET"],
  ]) {
    const error = Object.assign(new Error("database unavailable"), { code });
    await assert.rejects(
      openAtStartup(
        url,
        async () => {
          throw error;
        },
        async () => assert.fail("unexpected retry"),
      ),
      error,
    );
  }
});
