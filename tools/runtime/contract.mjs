import { readFileSync, writeFileSync } from "node:fs";
import { operations, VERSION } from "../../runtime/protocol/dist/index.js";
const ref = (name) => ({ $ref: "#/components/schemas/" + name });
const object = (properties = {}, required = []) => ({
  type: "object",
  properties,
  required,
});
const id = ref("Identifier"),
  str = { type: "string" },
  n = { type: "integer", minimum: 0 };
const identifiers =
  "sessionId requestId threadId turnId sourceTurnId runId agentId executionId receiptId commitId interactionId artifactId messageId subject".split(
    " ",
  );
const properties = {
  ...Object.fromEntries(identifiers.map((k) => [k, id])),
  expectedAgentVersion: id,
  expectedPlacementRevision: n,
  deviceId: id,
  taskBudget: object(
    {
      rootSessionId: id,
      rootTurnId: id,
      maxModelCalls: { type: "integer", minimum: 1, maximum: 1000 },
      maxParallel: { type: "integer", minimum: 1, maximum: 64 },
      deadline: n,
    },
    ["rootSessionId", "rootTurnId"],
  ),
  placementRevision: n,
  context: object(
    {
      format: { const: "agentrt.context.v1" },
      source: object(
        {
          service: { enum: ["local", "cloud"] },
          sessionId: id,
          sequence: { type: "string", pattern: "^[0-9]{1,20}$" },
          agentId: id,
          version: id,
          harness: id,
        },
        ["service", "sessionId", "sequence", "agentId", "version", "harness"],
      ),
      history: {
        type: "array",
        maxItems: 32,
        items: object({ turnId: id, input: str, output: str }, [
          "turnId",
          "input",
          "output",
        ]),
      },
      summary: str,
      resources: {
        type: "array",
        maxItems: 16,
        items: object({ name: id, text: str }, ["name", "text"]),
      },
    },
    ["format", "source", "history"],
  ),
  confirmedDigest: { type: "string", pattern: "^[a-f0-9]{64}$" },
  turnIds: { type: "array", items: id },
  summary: str,
  resources: {
    type: "array",
    maxItems: 16,
    items: object({ name: id, text: str }, ["name", "text"]),
  },
  instanceId: id,
  dispatchId: id,
  capacity: { type: "integer", minimum: 1, maximum: 1024 },
  version: id,
  offline: { type: "boolean" },
  harnessDevice: { type: ["string", "null"] },
  confirmDevices: object(),
  channel: { enum: ["heartbeat", "model", "hands"] },
  method: str,
  input: str,
  expiresAt: n,
  generation: n,
  position: n,
  expectedPosition: n,
  maxTokensPerTurn: { type: "integer", minimum: 1, maximum: 1000000000 },
  maxModelCalls: { type: "integer", minimum: 1, maximum: 1000 },
  until: n,
  allowed: { type: "boolean" },
  admit: { type: "boolean" },
  definition: object(),
  epoch: n,
  revision: n,
  iteration: n,
  checkpoint: object(),
  operation: object({ operationId: id, stepId: id, attemptId: id }, [
    "operationId",
    "stepId",
  ]),
  modelInput: object(),
  materials: { type: "array", items: object() },
  calls: {
    type: "array",
    items: object({ name: id, callId: id, args: object() }, [
      "name",
      "callId",
      "args",
    ]),
  },
  continueAfterModel: { type: "boolean" },
  wakeAt: n,
  delayMs: n,
  timerOnly: { type: "boolean" },
  programStep: object({ index: n, label: id }, ["index"]),
  business: object(),
  appState: object(),
  waitMs: { type: "integer", minimum: 0, maximum: 25000 },
  cursor: str,
  base64: { type: "string", contentEncoding: "base64" },
  name: str,
  role: { enum: ["viewer", "editor", "approver", "revoke"] },
  action: {
    enum: [
      "steer",
      "inject",
      "edit",
      "withdraw",
      "withdrawSignal",
      "pause",
      "resume",
      "cancel",
      "signal",
      "approve",
      "respond",
    ],
  },
};
const lease = ["sessionId", "turnId", "threadId", "epoch", "revision", "runId"];
const mandatory = {
  session: {
    list: [],
    submit: ["requestId", "input"],
    ack: ["consumer", "cursor"],
    consume: ["consumer"],
    cancelBatch: ["requestId", "turnIds"],
    receipt: ["requestId"],
    authorizeTool: [
      "executionId",
      "turnId",
      "threadId",
      "callId",
      "name",
      "args",
      "target",
    ],
    grant: ["generation", "allowed", "until"],
    control: ["requestId", "turnId", "action"],
    restore: ["requestId", "position", "expectedPosition"],
    share: ["subject", "role", "requestId"],
    turn: ["turnId"],
    graph: ["turnId"],
    upload: ["requestId", "name", "base64"],
    download: ["artifactId"],
    exportContext: [],
    importContext: ["requestId", "context", "confirmedDigest"],
    placement: [],
    configurePlacement: [
      "requestId",
      "expectedPlacementRevision",
      "harnessDevice",
      "tools",
    ],
    device: ["deviceId", "channel"],
    handoff: ["requestId", "from", "to", "workspace", "manifest"],
    openThread: ["threadId", "requestId"],
    fork: ["threadId", "requestId"],
  },
  worker: {
    presence: ["instanceId", "harness", "stateVersion", "version", "capacity"],
    confirmSignal: [
      "sessionId",
      "instanceId",
      "turnId",
      "runId",
      "epoch",
      "dispatchId",
    ],
    claim: ["harness", "stateVersion"],
    commit: [...lease, "commitId", "kind"],
    artifact: [...lease, "name", "requestId", "base64"],
    preview: [...lease, "text"],
    renew: lease,
    context: [...lease, "kind"],
  },
  execution: {
    presence: ["instanceId", "version", "capacity"],
    complete: ["sessionId", "executionId", "handle", "receiptId", "status"],
    stage: [
      "sessionId",
      "executionId",
      "iteration",
      "receiptId",
      "index",
      "name",
      "action",
    ],
    observe: ["sessionId", "executionId", "iteration", "status", "receiptId"],
    output: [
      "sessionId",
      "executionId",
      "iteration",
      "offset",
      "chunk",
      "receiptId",
    ],
    get: ["sessionId", "executionId"],
    renew: ["sessionId", "executionId", "iteration"],
  },
  admin: {
    inspect: ["sessionId", "turnId"],
    diagnostics: ["sessionId", "turnId"],
    expire: ["sessionId", "before"],
    access: ["subject", "enabled", "revision"],
    reconcile: ["sessionId", "executionId", "requestId", "status", "evidence"],
    ack: ["messageId", "receipt"],
    wake: ["messageId", "sessionId", "turnId", "generation"],
    drain: ["subject", "enabled"],
    compact: ["sessionId", "turnId"],
    purge: ["sessionId"],
  },
};
const fields = {
  session:
    "title includeMessages expectedRevision signalId previous reset jobId parentId status direction preview previewPosition handler agentId runId threadId cursor input expiresAt business limit after action approved interactionId result requestId turnId private name threadId base64 key value subject role sourceThreadId artifactId sourceTurnId expectedInputRevision",
  worker:
    "waitMs harness stateVersion definitionVersion commitId resultIds checkpoint appState consumed decision kind text usage results reason retry rawResponse modelInput purpose operation calls continueAfterModel stateChange materials key wakeAt",
  execution:
    "executionId receiptId operationId input offset iteration retryAfter status result handle tools workspace usage",
  admin: "executionId status evidence result",
};
const document = {
  openapi: "3.1.0",
  info: { title: "Agent Runtime", version: VERSION },
  security: [{ Bearer: [] }],
  components: {
    securitySchemes: { Bearer: { type: "http", scheme: "bearer" } },
    schemas: {
      Identifier: JSON.parse(
        readFileSync("runtime/protocol/schema.json", "utf8"),
      ).$defs.id,
      Response: object({ version: { const: VERSION }, data: object() }, [
        "version",
        "data",
      ]),
      Error: object(
        {
          error: object({ code: str, message: str, trace: str }, [
            "code",
            "message",
          ]),
        },
        ["error"],
      ),
    },
  },
  paths: {},
};

const json = (schema) => ({ "application/json": { schema } });
const responses = {
  200: { description: "Durable response", content: json(ref("Response")) },
  default: {
    description: "Rejected or transport failed",
    content: json(ref("Error")),
  },
};
const methods = [];
for (const [group, list] of Object.entries(operations)) {
  for (const op of list) {
    const name = group + "_" + op;
    methods.push(group + "/" + op);
    const required = [
      ...(group === "session" && op !== "list" ? ["sessionId"] : []),
      ...(mandatory[group][op] ?? []),
    ];
    const shape = object(
      Object.fromEntries(
        [
          ...new Set([
            ...required,
            ...(group === "session" && op === "fork" ? ["position"] : []),
            ...fields[group].split(" "),
            ...(name === "session_snapshot" ? ["windowSize"] : []),
            ...(name === "session_configurePlacement"
              ? ["confirmDevices"]
              : []),
            ...(name === "session_device"
              ? [
                  "method",
                  "workspace",
                  "manifest",
                  "stateVersion",
                  "harnessVersion",
                  "harness",
                  "modelEndpoint",
                  "tools",
                  "placementRevision",
                  "usage",
                  "operation",
                  "epoch",
                  "admit",
                  "iteration",
                  "decision",
                  "text",
                  "kind",
                  "receiptId",
                  "commitId",
                  "retry",
                  "executionId",
                  "revision",
                ]
              : []),
            ...(name === "session_exportContext"
              ? ["turnIds", "resources", "summary"]
              : []),
            ...(name === "session_submit"
              ? ["expectedPlacementRevision", "taskBudget"]
              : []),
            ...(name === "worker_claim"
              ? ["agentId", "instanceId", "sessionId", "dispatchId", "turnId"]
              : []),
            ...(name === "execution_claim"
              ? ["sessionId", "dispatchId", "waitMs", "instanceId"]
              : []),
            ...(name === "admin_diagnostics" ? ["after"] : []),
            ...(name === "admin_drain" ? ["instanceId"] : []),
            ...(name === "worker_presence" || name === "execution_presence"
              ? ["offline"]
              : []),
            ...(name === "admin_poll" ? ["waitMs"] : []),
            ...(name === "execution_renew" ? ["admit"] : []),
            ...(name === "worker_commit"
              ? ["programStep", "delayMs", "timerOnly"]
              : []),
            ...(group === "session" && ["create", "submit"].includes(op)
              ? ["expectedAgentVersion"]
              : []),
            ...(group === "session" && op === "create" ? ["definition"] : []),
            ...(group === "session" && op === "submit"
              ? ["maxModelCalls", "maxTokensPerTurn"]
              : []),
          ]),
        ].map((key) => [key, properties[key] ?? {}]),
      ),
      required,
    );
    if (name === "session_snapshot")
      shape.properties.windowSize = {
        type: "integer",
        minimum: 1,
        maximum: 250,
      };
    if (name === "worker_claim" || name === "execution_claim") {
      shape.if = { required: ["dispatchId"] };
      shape.then = {
        required:
          name === "worker_claim"
            ? ["sessionId", "turnId", "instanceId"]
            : ["sessionId", "executionId"],
        properties: { waitMs: { const: 0 } },
      };
    }
    if (name === "execution_complete") {
      shape.properties = Object.fromEntries(
        [...required, "result"].map((k) => [k, properties[k] ?? {}]),
      );
      shape.properties.handle = {
        type: "string",
        minLength: 1,
        maxLength: 2048,
      };
      shape.properties.status = { enum: ["succeeded", "failed", "canceled"] };
    }
    if (name === "execution_observe") {
      shape.properties.status = {
        enum: [
          "running",
          "succeeded",
          "failed",
          "canceled",
          "unknown",
          "unavailable",
        ],
      };
    }
    if (name === "execution_stage") {
      shape.properties.action = { enum: ["begin", "complete"] };
      shape.properties.input = {};
    }
    document.paths["/v1/" + group + "/" + op] = {
      post: {
        operationId: name,
        tags: [group],
        requestBody: {
          required: true,
          content: json({
            ...object({ version: { const: VERSION }, data: shape }, [
              "version",
              "data",
            ]),
            additionalProperties: false,
          }),
        },
        responses,
      },
    };
  }
}
document.paths["/v1/session/watch"] = {
  get: {
    operationId: "session_watch",
    parameters: [
      {
        name: "Last-Event-ID",
        in: "header",
        description:
          "Resume after this committed event. Takes precedence over cursor.",
        schema: str,
      },
      ...["sessionId", "threadId", "cursor", "preview"].map((name) => ({
        name,
        in: "query",
        required: name === "sessionId",
        schema: name === "preview" ? { type: "boolean" } : str,
      })),
    ],
    responses: {
      410: {
        description: "Expired cursor. Reload the snapshot before resuming.",
      },
      200: {
        description: "Committed events plus optional previews",
        content: { "text/event-stream": { schema: str } },
      },
      default: responses.default,
    },
  },
};
for (const [path, source] of [
  ["runtime/protocol/openapi.json", JSON.stringify(document, null, 2)],
  [
    "runtime/protocol/src/methods.ts",
    "// Generated with tools/contract.mjs\nexport type Method = " +
      methods.map((x) => JSON.stringify(x)).join(" | ") +
      ";",
  ],
  [
    "sdk/agent/runtime-java/src/main/java/com/alibaba/agentrt/OperationRef.java",
    "package com.alibaba.agentrt;\n\n// Generated with tools/contract.mjs\npublic record OperationRef(" +
      Object.keys(properties.operation.properties)
        .map((field) => "String " + field)
        .join(", ") +
      ") {}",
  ],
  [
    "sdk/agent/runtime-java/src/main/java/com/alibaba/agentrt/Methods.java",
    "package com.alibaba.agentrt;\n\n// Generated with tools/contract.mjs\npublic final class Methods {\n    private Methods() {}\n" +
      methods
        .map(
          (k) =>
            "    public static final String " +
            k
              .replace("/", "_")
              .replace(/[A-Z]/g, (c) => "_" + c)
              .toUpperCase() +
            " = " +
            JSON.stringify(k) +
            ";",
        )
        .join("\n") +
      "\n}",
  ],
]) {
  if (process.argv.includes("--check")) {
    if (readFileSync(path, "utf8") !== source + "\n")
      throw Error("Stale contract: " + path);
  } else writeFileSync(path, source + "\n");
}
