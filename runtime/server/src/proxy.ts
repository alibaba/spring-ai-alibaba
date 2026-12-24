import type { ServerResponse } from "node:http";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import {
  check,
  id,
  parseStrict,
  type Principal,
  type Data,
} from "@agentrt/protocol";
import type { DurableRuntime } from "@agentrt/core";

export interface Route {
  tenant: string;
  kind: "model" | "knowledge";
  name: string;
  url: string;
  authEnv?: string;
  models?: string[];
}
function post(
  routes: Route[],
  tenant: string,
  kind: Route["kind"],
  name: string,
  data: Data,
  signal: AbortSignal,
) {
  const route = routes.find(
    (r) => r.tenant === tenant && r.kind === kind && r.name === name,
  );
  check(route, "unconfigured upstream", "FORBIDDEN", 403);
  const url = new URL(route.url);
  check(
    !url.username &&
      !url.password &&
      ["http:", "https:"].includes(url.protocol),
    "invalid upstream",
  );
  if (kind === "model" && route.models)
    check(
      route.models.includes(data.model),
      "model unavailable",
      "FORBIDDEN",
      403,
    );
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
  };
  if (route.authEnv) {
    const token = process.env[route.authEnv];
    check(token, "upstream not configured", "UNAVAILABLE", 503);
    headers.authorization = "Bearer " + token;
  }
  return fetch(url, {
    method: "POST",
    redirect: "error",
    headers,
    body: JSON.stringify(data),
    signal: AbortSignal.any([
      signal,
      AbortSignal.timeout(kind === "model" ? 300000 : 12000),
    ]),
  });
}
export async function proxyModel(
  runtime: DurableRuntime,
  actor: Principal,
  routes: Route[],
  body: Data,
  res: ServerResponse,
  signal: AbortSignal,
) {
  const { agentrtLease, ...request } = body;
  check(
    agentrtLease && actor.kind === "worker",
    "worker lease required",
    "FORBIDDEN",
    403,
  );
  const binding = await runtime.call(actor, "worker", "context", {
    ...agentrtLease,
    kind: "model",
  });
  check(!binding.stop, "authorization changed", "FORBIDDEN", 403);
  if (binding.model)
    check(
      request.model === binding.model,
      "model binding changed",
      "FORBIDDEN",
      403,
    );
  const upstream = await post(
    routes,
    actor.tenant,
    "model",
    binding.metadata?.modelRef ?? "default",
    request,
    signal,
  );
  check(upstream.ok && upstream.body, "model request failed", "UPSTREAM", 502);
  res.writeHead(200, {
    "Content-Type": request.stream ? "text/event-stream" : "application/json",
    "Cache-Control": "no-store",
    "X-Accel-Buffering": "no",
  });
  await pipeline(Readable.fromWeb(upstream.body as any), res, { signal });
}
export async function retrieve(
  binding: Data,
  actor: Principal,
  routes: Route[],
  signal: AbortSignal,
) {
  check(!binding.stop, "authorization changed", "FORBIDDEN", 403);
  const documents: Data[] = [];
  for (const source of binding.metadata?.knowledge ?? []) {
    const key = id(source.name);
    if (typeof source.content === "string") {
      documents.push({
        name: key,
        version: source.revision,
        content: source.content,
      });
      continue;
    }
    const response = await post(
      routes,
      actor.tenant,
      "knowledge",
      key,
      { subject: binding.subject, query: binding.input, step: binding.step },
      signal,
    );
    check(response.ok && response.body, "retrieval failed", "UPSTREAM", 502);
    let raw = "";
    for await (const chunk of response.body.pipeThrough(
      new TextDecoderStream(),
    ) as any) {
      raw += chunk;
      check(raw.length <= 131072, "context too large");
    }
    const result = parseStrict(raw);
    check(
      Array.isArray(result.items) && result.items.length <= 100,
      "invalid documents",
    );
    documents.push({
      name: key,
      version: source.revision,
      items: result.items,
    });
  }
  check(JSON.stringify(documents).length <= 262144, "context too large");
  return { documents };
}
