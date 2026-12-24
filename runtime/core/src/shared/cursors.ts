import { check } from "@agentrt/protocol";
import { hash } from "./records.js";

export function cursor(
  tenant: string,
  sid: string,
  seq: number,
  tid?: string,
  stream: "events" | "history" | "reverse" | "runs" = "events",
) {
  return hash([stream, tenant, sid, tid ?? null]).slice(0, 20) + "." + seq;
}
export function parseCursor(
  raw: string,
  tenant: string,
  sid: string,
  tid?: string,
  stream: "events" | "history" | "reverse" | "runs" = "events",
) {
  const seq = Number(raw.split(".")[1]);
  check(
    Number.isSafeInteger(seq) &&
      seq >= 0 &&
      raw === cursor(tenant, sid, seq, tid, stream),
    "cursor belongs to a different stream",
  );
  return seq;
}
