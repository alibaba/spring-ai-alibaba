import { setTimeout as delay } from "node:timers/promises";
import { openDatabase, WriterUnavailable } from "@agentrt/storage";

// Only the idempotent schema bootstrap is retried. User transactions are never replayed here.
const transient = new Set([
  "ECONNREFUSED",
  "ECONNRESET",
  "EHOSTUNREACH",
  "ENETUNREACH",
  "EAI_AGAIN",
  "ETIMEDOUT",
  "57P03",
  "08001",
  "08006",
]);

function unavailable(error: unknown) {
  if (error instanceof WriterUnavailable) return true;
  if (!(error instanceof Error)) return false;
  if ("code" in error) return transient.has(String(error.code));
  return (
    error.message === "Connection terminated due to connection timeout" ||
    error.message === "Connection terminated unexpectedly"
  );
}

export async function openAtStartup(
  url?: string,
  connect = openDatabase,
  wait: (ms: number) => Promise<void> = delay,
) {
  if (!url || !/^postgres(ql)?:/.test(url)) return connect(url);
  for (let attempt = 0; ; attempt++) {
    try {
      return await connect(url);
    } catch (error) {
      if (attempt === 4 || !unavailable(error)) throw error;
      const ms = 500 * 2 ** attempt;
      console.warn("PostgreSQL unavailable at startup, retrying in %d ms", ms);
      await wait(ms);
    }
  }
}
