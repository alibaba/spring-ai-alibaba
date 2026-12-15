import { respond } from "./responses.mjs";
import { createServer } from "node:http";
import { randomUUID } from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";
import { once } from "node:events";

export async function fixture(port = 0) {
  const notices = [],
    jobs = new Map(),
    prompts = [],
    attempts = new Map();
  const options = {
    searches: 0,
    latency: 600,
    dropReceipt: false,
    dropModel: false,
    streamDelay: 20,
    calls: ["build"],
    hold: false,
  };
  const server = createServer(async (req, res) => {
    const url = new URL(req.url, "http://localhost");
    const send = (value, status = 200) => {
      res.writeHead(status, { "content-type": "application/json" });
      res.end(JSON.stringify(value));
    };
    let body = "";
    for await (const buf of req) body += buf;
    try {
      const data = JSON.parse(body || "{}");
      if (url.pathname === "/notify") {
        notices.push({ data, body, headers: req.headers });
        return send({}, notices.length === 1 ? 503 : 200);
      }
      if (url.pathname === "/config" && req.method === "POST")
        return send(Object.assign(options, data));
      if (url.pathname === "/stats")
        return send({
          jobs: [...jobs.values()],
          attempts: Object.fromEntries(attempts),
          prompts,
        });
      if (url.pathname === "/search")
        return send({
          items: [
            {
              id: "policy",
              version: ++options.searches,
              text: "policy-" + options.searches,
            },
          ],
        });
      if (url.pathname === "/v1/responses") {
        prompts.push(data);
        const history = JSON.stringify(data.input);
        const memory = options.calls[0] === "memory";
        const artifact = history.match(/artifact-[a-zA-Z0-9-]+/)?.[0];
        return respond(
          res,
          data,
          memory ? history.includes("remembered") : !!artifact,
          options.calls.length > 1 ? options.calls : options.calls[0],
          options.arguments ?? '{"project":"demo"}',
          memory ? "remembered" : "Completed " + artifact,
        );
      }
      if (url.pathname === "/v1/chat/completions") {
        prompts.push(data);
        const messages = data.messages;
        const answered = messages.at(-1).role === "tool";
        const calls = answered
          ? []
          : options.calls.map((name, i) => ({
              id: "call-" + prompts.length + "-" + i,
              type: "function",
              function: {
                name,
                arguments: options.arguments ?? '{"project":"demo"}',
              },
            }));
        const message = {
          role: "assistant",
          content: answered
            ? "Completed " + messages.at(-1).content
            : calls.length
              ? ""
              : "Hello",
          ...(calls.length ? { tool_calls: calls } : {}),
        };
        const id = randomUUID();
        const finish_reason = calls.length ? "tool_calls" : "stop";
        if (!data.stream)
          return send({
            id,
            object: "chat.completion",
            model: data.model,
            created: 123,
            choices: [{ index: 0, message, finish_reason }],
            usage: {
              prompt_tokens: 12,
              completion_tokens: 4,
              total_tokens: 16,
            },
          });
        res.writeHead(200, { "content-type": "text/event-stream" });
        const chunk = (delta, end = null) =>
          res.write(
            "data: " +
              JSON.stringify({
                id,
                object: "chat.completion.chunk",
                created: 123,
                model: data.model,
                choices: [{ delta, index: 0, finish_reason: end }],
              }) +
              "\n\n",
          );
        chunk({ role: "assistant", content: message.content.slice(0, 2) });
        await delay(options.streamDelay);
        if (options.dropModel) {
          options.dropModel = false;
          res.destroy();
          return;
        }
        chunk({ content: message.content.slice(2) });
        for (const [index, call] of calls.entries()) {
          chunk({
            tool_calls: [
              {
                ...call,
                index,
                function: {
                  name: call.function.name,
                  arguments: call.function.arguments.slice(0, 3),
                },
              },
            ],
          });
          chunk({
            tool_calls: [
              {
                index,
                function: { arguments: call.function.arguments.slice(3) },
              },
            ],
          });
        }
        chunk({}, finish_reason);
        res.end("data: [DONE]\n\n");
        return;
      }
      if (url.pathname.startsWith("/jobs")) {
        if (
          options.expect &&
          req.headers.authorization !== "Bearer " + options.expect
        )
          return send({ error: "credential required" }, 403);
        const key =
          req.headers["idempotency-key"] ||
          data.executionId ||
          url.pathname.split("/")[2];
        if (!key) return send({ error: "missing key" }, 400);
        if (req.method === "POST") {
          attempts.set(key, (attempts.get(key) || 0) + 1);
          if (!jobs.has(key))
            jobs.set(key, {
              executionId: key,
              handle: randomUUID(),
              status: "running",
              args: data.args,
              started: Date.now(),
            });
          if (options.dropReceipt) {
            options.dropReceipt = false;
            res.destroy();
            return;
          }
        }
        const job = jobs.get(key);
        if (!job) return send({ error: "unknown" }, 404);
        if (
          job.status === "running" &&
          !options.hold &&
          Date.now() - job.started >= options.latency
        ) {
          job.status = "succeeded";
          job.result = { artifact: "artifact-" + job.handle };
        }
        if (req.method === "DELETE" && job.status === "running")
          job.status = "canceled";
        return send(job);
      }
      send({ error: "not found" }, 404);
    } catch (error) {
      send({ error: error.message }, 400);
    }
  });
  server.listen(port, process.env.FIXTURE_HOST || "127.0.0.1");
  await once(server, "listening");
  return {
    server,
    options,
    prompts,
    notices,
    jobs,
    attempts,
    url: "http://127.0.0.1:" + server.address().port,
  };
}
if (
  process.argv[1]?.endsWith("/fixture.mjs") &&
  import.meta.url === new URL("file://" + process.argv[1]).href
) {
  console.log((await fixture(Number(process.env.PORT || 9401))).url);
}
