import { createHmac, timingSafeEqual } from "node:crypto";
import { check, id, parseStrict, type Principal } from "@agentrt/protocol";
import type { IncomingMessage } from "node:http";
export interface Access {
  tokens: Record<string, Principal>;
  routes?: import("./proxy.js").Route[];
  delegationKey?: string;
  platformKey?: string;
}
export function authenticate(req: IncomingMessage, access: Access): Principal {
  const raw = req.headers.authorization;
  check(raw?.startsWith("Bearer "), "missing credentials", "UNAUTHORIZED", 401);
  const token = raw!.slice(7);
  if (token.startsWith("platform.v1.")) {
    const key = access.platformKey;
    check(
      key && Buffer.byteLength(key) >= 32,
      "platform delegation disabled",
      "UNAUTHORIZED",
      401,
    );
    const fields = token.split(".");
    const signature = Buffer.from(fields[3] ?? "", "base64url");
    const expected = createHmac("sha256", key)
      .update("platform.v1." + fields[2])
      .digest();
    check(
      fields.length === 4 &&
        signature.length === expected.length &&
        timingSafeEqual(signature, expected),
      "invalid platform signature",
      "UNAUTHORIZED",
      401,
    );
    const grant = parseStrict(
      Buffer.from(fields[2], "base64url").toString("utf8"),
    );
    const now = Date.now();
    check(
      Number.isSafeInteger(grant.exp) &&
        grant.exp > now &&
        grant.exp <= now + 60000 &&
        req.method === "POST" &&
        req.url === "/v1/session/" + id(grant.operation),
      "invalid platform request",
      "FORBIDDEN",
      403,
    );
    return {
      kind: "user",
      tenant: id(grant.tenant),
      subject: id(grant.subject),
      platform: {
        sessionId: id(grant.sessionId),
        operation: grant.operation,
        digest: id(grant.digest),
      },
    };
  }
  if (Object.hasOwn(access.tokens, token)) return access.tokens[token];
  if (token.startsWith("agentrt.") && access.delegationKey) {
    const fields = token.split(".");
    const signed = createHmac("sha256", access.delegationKey)
      .update("agentrt." + fields[1])
      .digest();
    const sig = Buffer.from(fields[2] ?? "", "base64url");
    if (
      fields.length === 3 &&
      signed.length === sig.length &&
      timingSafeEqual(signed, sig)
    ) {
      const claim = parseStrict(Buffer.from(fields[1], "base64url").toString());
      const now = Date.now();
      check(
        Number.isSafeInteger(claim.exp) &&
          claim.exp > now &&
          claim.exp <= now + 300000,
        "expired delegation",
        "UNAUTHORIZED",
        401,
      );
      check(
        ["admin", "user", "hands", "worker"].includes(claim.kind),
        "invalid role",
        "FORBIDDEN",
        403,
      );
      return {
        tenant: id(claim.tenant),
        subject: id(claim.subject),
        kind: claim.kind,
        target: claim.target,
        owner: claim.owner,
        harnesses: claim.harnesses,
        modelRoutes: claim.modelRoutes,
        workerRole: claim.workerRole,
        queues: claim.queues,
        agentIds: claim.agentIds,
        definitionVersions: claim.definitionVersions,
        capabilities: claim.capabilities,
      };
    }
  }
  check(false, "invalid credentials", "UNAUTHORIZED", 401);
}

export function replaceCredentials(access: Access, next: Access) {
  check(
    !!next.tokens &&
      typeof next.tokens === "object" &&
      !Array.isArray(next.tokens),
    "credentials required",
  );
  for (const [token, p] of Object.entries(next.tokens)) {
    check(token.length >= 16 && !!p && typeof p === "object", "invalid token");
    id(p.tenant);
    id(p.subject);
    check(
      [
        "user",
        "worker",
        "admin",
        "hands",
        "connector",
        "relay",
        "completion",
      ].includes(p.kind),
      "invalid credential kind",
    );
  }
  for (const key of [next.platformKey, next.delegationKey])
    if (key !== undefined)
      check(
        typeof key === "string" && Buffer.byteLength(key) >= 32,
        "short key",
      );
  access.tokens = next.tokens;
  access.platformKey = next.platformKey;
  access.delegationKey = next.delegationKey;
}
