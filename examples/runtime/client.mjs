import { AgentClient } from "../../sdk/agent/runtime-ts/dist/index.js";

const client = new AgentClient(
  process.env.SAA_URL || "http://127.0.0.1:8100",
  process.env.SAA_TOKEN,
);
const session = process.env.SAA_SESSION
  ? client.open(process.env.SAA_SESSION)
  : await client.createSession({
      agentId: process.env.SAA_AGENT || "default",
      title: "跨端协作",
    });
const requestId = process.env.SAA_REQUEST || crypto.randomUUID();
const { turnId } = await session.submit(process.argv[2] || "请处理这项任务", {
  requestId,
});
console.log(
  JSON.stringify({ sessionId: session.sessionId, requestId, turnId }),
);
for await (const change of session.watch({ fromSnapshot: true })) {
  if (change.type === "committed") {
    if (change.event.turnId !== turnId) continue;
    console.log(change.event.type);
  }
  const turn = await session.turn(turnId);
  if (["failed", "succeeded", "canceled"].includes(turn.status)) {
    console.log(turn.status, turn.output ?? turn.reason ?? "");
    if (turn.status !== "succeeded") process.exitCode = 1;
    break;
  }
}
