import { randomUUID } from "node:crypto";
import type { Data } from "@agentrt/protocol";

// This window only bridges live platform polls. It never advances an event cursor.
// The first poll (including reconnect) starts at the head. Process changes discard the window.
export class PreviewWindow {
  private id = randomUUID();
  private position = 0;
  private windows = new Map<
    string,
    { offset: number; at: number; item: Data }[]
  >();
  private order = new Map<number, string>();
  constructor(private now: () => number = Date.now) {}
  push(key: string, item: Data) {
    const window = this.windows.get(key) ?? [];
    this.windows.set(key, window);
    const offset = ++this.position;
    window.push({ at: this.now(), offset, item });
    this.order.set(offset, key);
    // One noisy session cannot evict every other session's live preview.
    if (window.length > 64) this.order.delete(window.shift()!.offset);
    if (this.order.size > 512) {
      const oldest = this.order.values().next().value!;
      const queue = this.windows.get(oldest)!;
      this.order.delete(queue.shift()!.offset);
      if (!queue.length) this.windows.delete(oldest);
    }
  }
  read(key: string, threadId?: string, after?: string) {
    const previewPosition = this.id + "." + this.position;
    if (typeof after !== "string" || !after.startsWith(this.id + "."))
      return { previewPosition, previews: [] };
    const n = Number(after.split(".")[1]);
    const since = this.now() - 2000;
    const previews = (this.windows.get(key) ?? [])
      .filter(
        (e) =>
          e.offset > n &&
          e.at >= since &&
          (!threadId || threadId === e.item.threadId),
      )
      .map((e) => e.item);
    return { previewPosition, previews };
  }
}
