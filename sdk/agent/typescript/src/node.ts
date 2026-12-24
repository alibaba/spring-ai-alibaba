// Connection and credential storage shared by the CLI and ACP bridge.
import { AgentClient, type Mode } from "./client.js";
import { createHash, randomUUID } from "node:crypto";
import {
  mkdirSync,
  readFileSync,
  renameSync,
  writeFileSync,
  rmSync,
} from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
export { runDevice, pairDirectory, readDeviceText } from "./device-worker.js";
export * from "./session-device.js";
import { ManagedAgentClient, type Space } from "./managed.js";
const digest = (key: string) => createHash("sha256").update(key).digest("hex");
const dir = () =>
  join(process.env.AGENTRT_HOME || join(homedir(), ".agentrt"), "managed");
function read(path: string) {
  try {
    return readFileSync(path, "utf8").trim();
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code !== "ENOENT") throw e;
    return "";
  }
}
function save(path: string, value: string) {
  mkdirSync(dir(), { recursive: true, mode: 0o700 });
  const tmp = path + "." + randomUUID();
  writeFileSync(tmp, value + "\n", { flag: "wx", mode: 0o600 });
  renameSync(tmp, path);
}
export function managedProfile(
  url = process.env.AGENTRT_URL || "http://127.0.0.1:18080",
) {
  const endpoint = new URL(url);
  if (
    !["http:", "https:"].includes(endpoint.protocol) ||
    endpoint.username ||
    endpoint.password ||
    endpoint.search ||
    endpoint.hash
  )
    throw Error("Invalid Managed Agents URL");
  const base = endpoint.href.replace(/\/$/, "");
  const file = join(dir(), digest(base) + ".token");
  // Persist only routing hints. A scope selection grants no authority. Session
  // access remains subject to Agent Service checks on every request.
  type Route = Pick<Space, "tenant" | "name" | "kind">;
  const routes = (token: string) =>
    join(dir(), digest(JSON.stringify([base, digest(token)])) + ".routes");
  const rememberRoutes = (token: string, spaces: Route[]) =>
    save(
      routes(token),
      JSON.stringify(
        spaces.map(({ tenant, name, kind }) => ({ tenant, name, kind })),
      ),
    );

  return {
    base,
    store: (token: string, spaces: Space[] = []) => {
      const prior = read(file);
      if (prior && prior !== token) rmSync(routes(prior), { force: true });
      rememberRoutes(token, spaces);
      save(file, token);
    },
    clear: () => {
      const prior = read(file);
      if (prior) rmSync(routes(prior), { force: true });
      rmSync(file, { force: true });
    },
    async connect(options: { tenant?: string; namespace?: string } = {}) {
      const token =
        process.env.AGENTRT_TOKEN ||
        (process.env.AGENTRT_TOKEN_FILE
          ? read(process.env.AGENTRT_TOKEN_FILE)
          : read(file));
      if (!token) throw Error("Run agentrt login or configure AGENTRT_TOKEN_FILE");
      const tenant = options.tenant || process.env.AGENTRT_TENANT;
      const namespace = options.namespace || process.env.AGENTRT_NAMESPACE;
      const matches = (spaces: Route[]) =>
        spaces.filter(
          (s) =>
            (!tenant || s.tenant === tenant) &&
            (namespace ? s.name === namespace : s.kind === "personal"),
        );
      let scope: Pick<Route, "tenant" | "name">;
      if (tenant && namespace) {
        scope = { tenant, name: namespace };
      } else {
        let found = matches(JSON.parse(read(routes(token)) || "[]"));
        if (found.length !== 1) {
          const spaces = await ManagedAgentClient.spaces(base, token);
          rememberRoutes(token, spaces);
          found = matches(spaces);
        }
        if (found.length !== 1)
          throw Error("Choose an authorized tenant and namespace explicitly");
        scope = found[0]!;
      }
      const client = new ManagedAgentClient(base, token, scope);
      const selected = join(
        dir(),
        digest(
          JSON.stringify([
            base,
            digest(token),
            client.space.tenant,
            client.space.name,
            process.cwd(),
          ]),
        ) + ".session",
      );
      return {
        client,
        selected: read(selected),
        remember: (id: string) => save(selected, id),
      };
    },
  };
}

export const sessionBookmarks = {
  async load(scope: string) {
    const value = read(join(dir(), digest(scope) + ".cursor"));
    return value
      ? (JSON.parse(value) as import("./client.js").StreamBookmark)
      : undefined;
  },
  async save(bookmark: import("./client.js").StreamBookmark) {
    save(
      join(dir(), digest(bookmark.scope) + ".cursor"),
      JSON.stringify(bookmark),
    );
  },
};
export const clientHome = () => process.env.AGENTRT_HOME || join(homedir(), ".agentrt");
function connectionPath() {
  return join(clientHome(), "connection.json");
}
export function connection(mode?: string, url?: string) {
  const selected = JSON.parse(read(connectionPath()) || "{}");
  const name = mode ?? process.env.AGENTRT_MODE ?? selected.mode ?? "cloud";
  if (name !== "local" && name !== "cloud")
    throw Error("Select local or cloud");
  const endpoint = new URL(
    url ||
      process.env.AGENTRT_URL ||
      (selected.mode === name && selected.endpoint) ||
      (name === "local" ? "http://127.0.0.1:8100" : "http://127.0.0.1:18080"),
  );
  if (
    !["http:", "https:"].includes(endpoint.protocol) ||
    endpoint.username ||
    endpoint.password ||
    endpoint.search ||
    endpoint.hash
  )
    throw Error("Invalid service URL");
  return { mode: name as Mode, endpoint: endpoint.href.replace(/\/$/, "") };
}
export function selectConnection(mode: string, url?: string) {
  const choice = connection(mode, url);
  save(connectionPath(), JSON.stringify(choice));
  return choice;
}
export function localToken(endpoint: string) {
  if (process.env.AGENTRT_TOKEN) return process.env.AGENTRT_TOKEN;
  if (process.env.AGENTRT_TOKEN_FILE) return read(process.env.AGENTRT_TOKEN_FILE);
  const saved = JSON.parse(read(join(clientHome(), "client.json")) || "{}");
  return saved.tokens?.[endpoint] as string | undefined;
}
export async function connectProfile(options = connection()) {
  if (options.mode === "cloud")
    return new AgentClient(
      (await managedProfile(options.endpoint).connect()).client,
    );
  const token = localToken(options.endpoint);
  if (!token) throw Error("Run agentrt login or set AGENTRT_TOKEN");
  return AgentClient.connect({ ...options, token });
}
