import { randomUUID } from "node:crypto";
import type { Data } from "@agentrt/protocol";

// This window only bridges live platform polls. It never advances an event cursor.
// The first poll (including reconnect) starts at the head. Process changes discard the window.
export class PreviewWindow {
  private id = randomUUID();
  private position = 0;
  private entries: { key: string; at: number; offset: number; item: Data }[] =
    [];
  constructor(private now: () => number = Date.now) {}
  push(key: string, item: Data) {
    this.entries.push({ key, at: this.now(), offset: ++this.position, item });
    if (this.entries.length > 512) this.entries.shift();
  }
  read(key: string, threadId?: string, after?: string) {
    const previewPosition = this.id + "." + this.position;
    if (typeof after !== "string" || !after.startsWith(this.id + "."))
      return { previewPosition, previews: [] };
    const n = Number(after.split(".")[1]);
    const since = this.now() - 2000;
    const previews = this.entries
      .filter(
        (e) =>
          e.key === key &&
          e.offset > n &&
          e.at >= since &&
          (!threadId || threadId === e.item.threadId),
      )
      .slice(-64)
      .map((e) => e.item);
    return { previewPosition, previews };
  }
}
