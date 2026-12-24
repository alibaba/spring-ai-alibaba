import assert from "node:assert/strict";
import test from "node:test";
import { personalCli } from "../../clients/cli/dist/personal.js";

test("CLI confirms exactly the cloud session, target and retained device bindings reviewed by this login", async (t) => {
  const previous = { env: process.env, argv: process.argv };
  t.after(() => Object.assign(process, previous));
  process.env = {
    ...process.env,
    AGENTRT_TOKEN: "user-token-for-tests",
    AGENTRT_TENANT: "tenant",
    AGENTRT_NAMESPACE: "home",
  };
  const desk = {
    deviceId: "desk",
    workspace: "private",
    tools: ["read_file", "write_file"],
    modelEndpoint: "https://model.example",
    confirmation: "confirmed-desk",
    inference: true,
    manifest: "a".repeat(64),
    expires: 1234,
  };
  const laptop = {
    ...desk,
    deviceId: "laptop",
    confirmation: "confirmed-laptop",
  };
  const view = {
    harness: "pi",
    model: "model",
    definitionVersion: "1",
    stateVersion: "1",
    revision: 3,
    blockers: [],
    devices: [desk, laptop],
    portable: true,
    tools: { read_file: "laptop" },
    availableTools: ["read_file", "write_file"],
  };
  const changes = [];
  t.mock.method(globalThis, "fetch", async (_, init) => {
    const { operation, payload } = JSON.parse(init.body);
    if (operation === "placement") return Response.json(view);
    assert.equal(operation, "configurePlacement");
    changes.push(payload);
    return Response.json({ revision: 4 });
  });
  let last;
  t.mock.method(console, "log", (message) => {
    last = JSON.parse(message);
  });
  const run = async (args, sid = "original") => {
    process.argv = [
      "node",
      "agentrt",
      "--json",
      "--session",
      sid,
      "placement",
      ...args,
    ];
    await personalCli("https://gateway.example");
    return last;
  };
  assert.equal((await run([])).revision, 3);
  const choose = ["harness", "desk"];
  const preview = await run(choose);
  assert.equal(preview.next.harnessDevice, "desk");
  assert.equal(preview.devices[0].modelEndpoint, desk.modelEndpoint);
  assert.match(preview.digest, /^[a-f0-9]{64}$/);
  assert.ok(!JSON.stringify(preview).includes(process.env.AGENTRT_TOKEN));
  const flags = ["--revision", "3", "--confirm", preview.digest, "--yes"];
  await assert.rejects(
    run([...choose, "--revision", "3", "--yes"]),
    /confirmation/,
  );
  await assert.rejects(run([...choose, ...flags], "other"), /confirmation/);
  await assert.rejects(
    run(["tool", "read_file", "desk", ...flags]),
    /confirmation/,
  );
  process.env.AGENTRT_TOKEN = "new-login";
  await assert.rejects(run([...choose, ...flags]), /confirmation/);
  process.env.AGENTRT_TOKEN = "user-token-for-tests";
  desk.modelEndpoint = "https://other.example";
  await assert.rejects(run([...choose, ...flags]), /confirmation/);
  desk.modelEndpoint = "https://model.example";
  laptop.manifest = "b".repeat(64);
  await assert.rejects(run([...choose, ...flags]), /confirmation/);
  laptop.manifest = "a".repeat(64);
  view.revision++;
  await assert.rejects(run([...choose, ...flags]), /confirmation/);
  view.revision--;
  view.blockers.push("unfinished_turns");
  assert.equal((await run(choose)).digest, undefined);
  await assert.rejects(run([...choose, ...flags]), /unfinished_turns/);
  view.blockers.length = 0;
  assert.equal(changes.length, 0);
  desk.expires++;
  view.devices.reverse();
  await run([...choose, ...flags]);
  assert.deepEqual(changes[0], {
    harnessDevice: "desk",
    tools: { read_file: "laptop" },
    expectedPlacementRevision: 3,
    confirmDevices: { desk: "confirmed-desk", laptop: "confirmed-laptop" },
  });
  const back = ["tool", "read_file", "cloud"];
  const second = await run(back);
  await run([...back, ...second.apply.split(" ")]);
  assert.deepEqual(changes[1].tools, {});
  assert.equal(changes.length, 2);
  view.devices = [];
  view.harnessDevice = "laptop";
  assert.equal((await run(back)).digest, undefined);
  const reset = await run(["cloud"]);
  assert.deepEqual(reset.next, { harnessDevice: null, tools: {} });
  await run(["cloud", ...reset.apply.split(" ")]);
  assert.deepEqual(changes[2], {
    expectedPlacementRevision: 3,
    harnessDevice: null,
    tools: {},
    confirmDevices: {},
  });
});
