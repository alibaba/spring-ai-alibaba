import { randomBytes } from "node:crypto";
import { mkdirSync, writeFileSync, readFileSync } from "node:fs";
const key = () => randomBytes(32).toString("base64url");
const user = key(),
  review = key(),
  worker = key(),
  hands = key(),
  admin = key();
const tenant = "local";
const tokens = {
  [user]: { tenant, subject: "developer", kind: "user" },
  [review]: { tenant, subject: "reviewer", kind: "user" },
  [worker]: {
    tenant,
    subject: "spring",
    kind: "worker",
    harnesses: ["spring-ai", "typescript", "echo"],
  },
  [hands]: { tenant, subject: "desktop", kind: "hands", target: "desktop" },
  [admin]: { tenant, subject: "operator", kind: "admin" },
};
const schema = {
  type: "object",
  properties: { project: { type: "string" } },
  required: ["project"],
};
const def = {
  id: "default",
  version: "1",
  harness: "spring-ai",
  stateVersion: "1",
  instructions: "Assist the user. Report tool results clearly.",
  tools: [
    {
      name: "build",
      description: "Build a project remotely",
      schema,
      route: "connector",
      target: "ci",
      idempotent: true,
    },
  ],
};
const agents = [
  def,
  JSON.parse(readFileSync("examples/runtime/device-agent.json", "utf8")),
  { ...def, id: "review", tools: [{ ...def.tools[0], approval: true }] },
  { ...def, id: "echo", harness: "echo" },
  { ...def, id: "typescript", harness: "typescript" },
];
mkdirSync(".agentrt", { mode: 0o700, recursive: true });
const save = (name, text) =>
  writeFileSync(".agentrt/" + name, text, { mode: 0o600, flag: "wx" });
save(
  "config.json",
  JSON.stringify(
    {
      tokens,
      agents,
      connectors: [
        {
          tenant,
          target: "ci",
          url: process.env.JOB_URL || "http://127.0.0.1:9401/jobs",
        },
      ],
    },
    null,
    2,
  ),
);
save(
  "local.env",
  Object.entries({
    AGENTRT_TOKEN: user,
    AGENTRT_REVIEW_TOKEN: review,
    AGENTRT_WORKER_TOKEN: worker,
    AGENTRT_HANDS_TOKEN: hands,
    AGENTRT_ADMIN_TOKEN: admin,
    POSTGRES_PASSWORD: key(),
  })
    .map(([k, v]) => k + "=" + v)
    .join("\n") + "\n",
);
console.log(
  "Created .agentrt/config.json and .agentrt/local.env with per-role credentials.",
);
