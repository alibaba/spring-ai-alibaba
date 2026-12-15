export type Json =
  string | boolean | number | null | Json[] | { [key: string]: Json };
export type Data = Record<string, any>;
export type ObservableState = { version: number; value: Data };
export type PatchOp =
  | { op: "add" | "test" | "replace"; path: string; value: Json }
  | { op: "remove"; path: string }
  | { op: "move" | "copy"; path: string; from: string };
export type StateChange = { baseVersion: number; patch: PatchOp[] };
export class Fault extends Error {
  constructor(
    public code: string,
    message: string,
    public status = 400,
  ) {
    super(message);
  }
}
export function check(
  value: unknown,
  msg: string,
  code = "INVALID",
  status = 400,
): asserts value {
  if (!value) throw new Fault(code, msg, status);
}
export function obj(v: unknown): Data {
  check(
    v !== null && typeof v === "object" && !Array.isArray(v),
    "object required",
  );
  return v as Data;
}
export function canonical(v: unknown): string {
  if (Array.isArray(v)) return "[" + v.map(canonical).join(",") + "]";
  if (v !== null && typeof v === "object") {
    const o = v as Data;
    return (
      "{" +
      Object.keys(o)
        .filter((k) => o[k] !== undefined)
        .sort()
        .map((k) => JSON.stringify(k) + ":" + canonical(o[k]))
        .join(",") +
      "}"
    );
  }
  check(
    v !== undefined && (typeof v !== "number" || Number.isFinite(v)),
    "invalid json",
  );
  return JSON.stringify(v);
}
// Apply a complete change or throw. The previous snapshot is never mutated.
export function applyStateChange(
  state: ObservableState,
  change: StateChange,
): ObservableState {
  check(
    state.version === change?.baseVersion,
    "state snapshot required",
    "RESET_REQUIRED",
    409,
  );
  check(
    Array.isArray(change.patch) &&
      change.patch.length > 0 &&
      change.patch.length <= 128,
    "invalid patch",
  );
  let root: Data = structuredClone(state.value);
  const pointer = (path: string) => {
    check(
      typeof path === "string" &&
        (path === "" || path.startsWith("/")) &&
        path.length <= 1024,
      "invalid JSON pointer",
    );
    const parts = path.split("/").slice(1);
    return parts.map((part) => {
      check(!/~(?![01])/.test(part), "invalid pointer escape");
      const k = part.replaceAll("~1", "/").replaceAll("~0", "~");
      check(
        !["__proto__", "prototype", "constructor"].includes(k),
        "unsafe path",
      );
      return k;
    });
  };
  const locate = (path: string, append = false) => {
    const parts = pointer(path);
    let parent: any = root;
    for (const [i, k] of parts.entries()) {
      check(parent !== null && typeof parent === "object", "invalid parent");
      const last = i === parts.length - 1;
      if (Array.isArray(parent)) {
        if (append && last && k === "-")
          return { parent, key: String(parent.length) };
        check(
          /^(0|[1-9][0-9]*)$/.test(k) &&
            Number(k) < parent.length + Number(append && last),
          "invalid array index",
        );
      }
      if (!last || !append)
        check(Object.hasOwn(parent, k), "missing patch path");
      if (last) return { parent, key: k };
      parent = parent[k];
    }
    return { parent: null, key: "" };
  };
  const get = (path: string) => {
    const { parent, key } = locate(path);
    return parent === null ? root : (parent as Data)[key];
  };
  const remove = (path: string) => {
    const { parent, key } = locate(path);
    check(parent, "cannot remove root");
    if (Array.isArray(parent)) parent.splice(Number(key), 1);
    else delete parent[key];
  };
  for (const changeOp of change.patch) {
    const item = obj(changeOp);
    const { op, path } = item;
    if (op === "remove") {
      remove(path);
      continue;
    }
    if (op === "test") {
      check(
        canonical(get(path)) === canonical(item.value),
        "patch test failed",
        "CONFLICT",
        409,
      );
      continue;
    }
    check(
      ["add", "replace", "move", "copy"].includes(op),
      "unsupported patch operation",
    );
    const value = structuredClone(
      op === "move" || op === "copy" ? get(item.from) : item.value,
    );
    check(value !== undefined, "patch value required");
    if (op === "move") {
      check(!path.startsWith(item.from + "/"), "cannot move into descendant");
      remove(item.from);
    }
    const { parent, key } = locate(path, op !== "replace");
    if (parent === null) root = obj(value);
    else if (op !== "replace" && Array.isArray(parent))
      parent.splice(Number(key), 0, value);
    else (parent as Data)[key] = value;
    check(JSON.stringify(root).length <= 262144, "state too large");
  }
  return { version: state.version + 1, value: root };
}

type StateUpdate =
  | { type: "snapshot"; snapshot: { threads: Data[] } }
  | {
      type: "committed";
      event: { type: string; threadId?: string; data: Data };
    }
  | { type: "preview" };

/** Both clients subscribe using their own transport and authenticated snapshot. */
export async function* followState(
  threadId: string,
  open: () => AsyncIterable<StateUpdate>,
): AsyncGenerator<ObservableState> {
  let resetPending = false;
  for (;;) {
    let current: ObservableState | undefined;
    let restart = false;
    for await (const update of open()) {
      if (update.type === "snapshot") {
        const state = update.snapshot.threads.find(
          (t) => t.threadId === threadId,
        )?.observable;
        check(
          state && Number.isSafeInteger(state.version) && state.version >= 0,
          "no public state for thread",
          "NOT_FOUND",
          404,
        );
        current = { version: state.version, value: obj(state.value) };
      } else {
        if (
          update.type !== "committed" ||
          update.event.type !== "state.patch" ||
          update.event.threadId !== threadId
        )
          continue;
        const change = update.event.data;
        if (
          current &&
          Number.isSafeInteger(change.version) &&
          change.version <= current.version
        )
          continue;
        if (
          !current ||
          current.version !== change.baseVersion ||
          change.version !== current.version + 1
        ) {
          check(!resetPending, "state gap after resync", "RESET_REQUIRED", 409);
          resetPending = restart = true;
          break;
        }
        current = applyStateChange(current, {
          baseVersion: change.baseVersion,
          patch: change.patch,
        });
        resetPending = false;
      }
      yield structuredClone(current);
    }
    if (!restart) return;
  }
}
