import { AgentSession } from "@agentrt/agent-sdk";
import { sessionBookmarks } from "@agentrt/agent-sdk/node";
import { createInterface } from "node:readline/promises";
import { stdin, stdout } from "node:process";

type Options = {
  request?: string;
  thread?: string;
  cursor?: string;
  window?: string;
  subscriber?: string;
  revision?: string;
  json?: boolean;
  follow?: boolean;
};
export function windowSize(value?: string) {
  if (value === undefined) return;
  const n = Number(value);
  if (!Number.isInteger(n) || n < 1 || n > 250)
    throw Error("--window must be 1..250");
  return n;
}

export async function runSession(
  session: AgentSession,
  command: string,
  args: string[],
  v: Options,
  print: (value: unknown) => void,
  display: () => Promise<void>,
) {
  const size = windowSize(v.window);
  const end = ["succeeded", "failed", "canceled", "interrupted"];
  async function watch(target?: string) {
    for await (const change of session.watch({
      threadId: v.thread,
      cursor: v.cursor,
      fromSnapshot: !v.cursor,
      windowSize: size,
      includeMessages: v.window !== undefined,
      preview: !v.json,
    })) {
      if (change.type === "snapshot") {
        await display();
        if (
          target &&
          change.snapshot.turns.some(
            (t) => t.turnId === target && end.includes(t.status),
          )
        )
          return;
      } else if (change.type === "preview")
        stdout.write(change.preview.text ?? "");
      else {
        const e = change.event;
        if (v.json) print(e);
        else if (
          session.cloud &&
          /^(turn|tool|interaction|approval)\./.test(e.type)
        )
          await display();
        else
          console.log(
            e.type,
            e.data?.output ?? e.data?.name ?? e.data?.reason ?? "",
            e.data?.interactionId ?? "",
          );
        if (
          target &&
          target === e.turnId &&
          end.some((status) => e.type === "turn." + status)
        )
          return;
      }
    }
  }
  async function send(input: string, follow = false) {
    if (!input.trim()) throw Error("Missing input");
    const requestId = v.request ?? crypto.randomUUID();
    if (!v.json)
      console.error("Session", session.sessionId, "Request", requestId);
    const receipt = await session.submit(input, {
      requestId,
      threadId: v.thread,
      ...(v.revision && { expectedPlacementRevision: Number(v.revision) }),
    });
    print({ sessionId: session.sessionId, ...receipt });
    if (follow) await watch(receipt.turnId);
  }
  const required = (val: string, name: string) => {
    if (!val) throw Error("Missing " + name);
    return val;
  };
  switch (command) {
    case "reference":
      print(session.reference(v.thread));
      break;
    case "follow":
      await session.follow(
        required(args[0], "subscription name"),
        sessionBookmarks,
        async (change) => print(change),
        {
          threadId: v.thread,
          preview: !v.json,
          windowSize: size,
          includeMessages: v.window !== undefined,
        },
      );
      break;
    case "watch":
      await watch();
      break;
    case "status":
      await display();
      break;
    case "send":
      await send(args.join(" "), v.follow);
      break;
    case "approve":
    case "deny":
      print(
        await session.approve(
          required(args[0], "turn"),
          required(args[1], "interaction"),
          command === "approve",
          v.thread,
          v.request,
        ),
      );
      break;
    case "steer":
      print(
        await session.steer(
          required(args[0], "turn"),
          required(args.slice(1).join(" "), "input"),
          v.thread,
          v.request,
        ),
      );
      break;
    case "cancel":
      print(
        await session.cancel(required(args[0], "turn"), v.thread, v.request),
      );
      break;
    case "chat": {
      if (v.request) throw Error("Use --request with a single send");
      const terminal = createInterface({ input: stdin, output: stdout });
      try {
        for (;;) {
          const line = (await terminal.question("› ")).trim();
          if (line === "/exit") break;
          if (line) await send(line, true);
        }
      } finally {
        terminal.close();
      }
      break;
    }
    default:
      return false;
  }
  return true;
}
