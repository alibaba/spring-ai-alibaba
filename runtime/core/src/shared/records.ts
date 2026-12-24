import {
  canonical,
  check,
  integer,
  type Data,
  type Definition,
  type ExecutionPlacement,
} from "@agentrt/protocol";
import { createHash, randomUUID } from "node:crypto";

export const NEVER = Number.MAX_SAFE_INTEGER;
export const uuid = () => randomUUID();
export const hash = (d: unknown) =>
  createHash("sha256").update(canonical(d)).digest("hex");
export const peerSubject = (sk: [string, string], owner: string) =>
  "peer:" + hash([...sk, owner]);
export const deviceTarget = (
  sk: [string, string],
  owner: string,
  device: string,
) => "personal:" + hash([...sk, owner, device]);
export function conflict(
  v: unknown,
  message = "conflicting submission",
): asserts v {
  check(v, message, "CONFLICT", 409);
}
export function allow(v: unknown): asserts v {
  check(v, "forbidden", "FORBIDDEN", 403);
}
export function found<T>(v: T): NonNullable<T> {
  check(v != null, "not found", "NOT_FOUND", 404);
  return v;
}
export function bound(v: number | undefined, def: number, max: number) {
  return integer(v ?? def, 1, max);
}
export interface Session {
  title: string;
  owner: string;
  createdAt: number;
  closed: boolean;
  fingerprint: string;
  grant?: { generation: number; allowed: boolean; until: number };
  placement?: ExecutionPlacement;
  imported?: import("@agentrt/protocol").TransferPreview;
  peerBindings?: Record<string, string>;
  devices?: Record<string, string>;
  manifests?: Record<string, string>;
}
export interface Thread {
  threadId: string;
  definition: Definition;
  closed: boolean;
  checkpoint: Data;
  appState: Data;
  parent?: Data;
  epoch: number;
}
