import {
  canonical,
  check,
  integer,
  type Data,
  type Definition,
} from "@saa/protocol";
import { createHash, randomUUID } from "node:crypto";

export const NEVER = Number.MAX_SAFE_INTEGER;
export const uuid = () => randomUUID();
export const hash = (d: unknown) =>
  createHash("sha256").update(canonical(d)).digest("hex");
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
