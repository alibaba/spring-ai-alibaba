import { Fault, type Data } from "./shared.js";
import type { ManagedAgent, ManagedAgentClient } from "./managed.js";

export const PERSONAL_AGENT = "personal-default";
export interface ManagedDefinition {
  version: number;
  name: string;
  model: string;
  system: string;
  description?: string;
  readonly harness?: string;
  readonly harnessVersion?: string;
  maxIters: number;
  defaultMemoryStoreIds: string[];
  defaultVaultIds?: string[];
  defaultEnvironmentId?: string;
  workspaceId?: string;
  workspaceBinding?: {
    version: number;
    overrides: string[];
    instructions?: string;
    digest?: string;
  };
  skills?: Data[];
  tools?: Data[];
  mcpServers?: Data[];
  multiagent?: Data;
}
export interface AgentPublication {
  agent: ManagedAgent;
  definition: ManagedDefinition;
}
export interface MemoryStoreInfo {
  id: string;
  name: string;
  description?: string;
}
export interface ManagedMemory {
  id: string;
  path: string;
  storeId: string;
  content: string;
  headVersion: number;
  updatedAt: number;
}
export interface ManagedWorkspaceInfo {
  id: string;
  name: string;
  description?: string;
  version: number;
}
export interface WorkspaceRevision {
  version: number;
  draftVersion: number;
  digest: string;
  createdAt: number;
  files: Record<string, string>;
}
export interface ManagedSkill {
  dirName: string;
  name: string;
  description?: string;
  markdown?: string;
  resources?: Record<string, string>;
}
export interface McpServer extends Data {
  name: string;
  url: string;
  transport: string;
}
export interface WorkspaceTools {
  tools: Data[];
  mcpServers: McpServer[];
}

function part(value: string) {
  if (!value || value === "." || value === ".." || /[\\/\x00-\x1f]/.test(value))
    throw new Fault("PATH", "Invalid resource path");
  return encodeURIComponent(value);
}
function relative(value: string) {
  return value.split("/").map(part).join("/");
}

export class ManagedMemoryStore {
  private base: string;
  constructor(
    private client: ManagedAgentClient,
    readonly id: string,
  ) {
    this.base = "/api/memory-stores/" + part(id);
  }
  private path(path: string) {
    if (path.startsWith("versions/"))
      throw new Fault("PATH", "Reserved memory prefix");
    return this.base + "/memories/" + relative(path);
  }
  info() {
    return this.client.call<MemoryStoreInfo>(this.base);
  }
  list() {
    return this.client.call<ManagedMemory[]>(this.base + "/memories");
  }
  get(path: string) {
    return this.client.call<ManagedMemory>(this.path(path));
  }
  put(path: string, content: string, expectedVersion: number) {
    if (!Number.isSafeInteger(expectedVersion) || expectedVersion < 0)
      throw new Fault("VERSION", "Expected a memory version (0 for create)");
    return this.client.call<ManagedMemory>(
      this.path(path),
      { content, expectedVersion },
      undefined,
      undefined,
      "PUT",
    );
  }
  versions(path: string) {
    return this.client.call<
      { version: number; content: string; createdAt: number }[]
    >(this.base + "/memories/versions/" + relative(path));
  }
  delete(path: string, expectedVersion?: number) {
    if (
      expectedVersion !== undefined &&
      (!Number.isSafeInteger(expectedVersion) || expectedVersion < 1)
    )
      throw new Fault("VERSION", "Use the latest memory revision");
    return this.client.call<void>(
      this.path(path) +
        (expectedVersion === undefined
          ? ""
          : "?expectedVersion=" + expectedVersion),
      undefined,
      undefined,
      undefined,
      "DELETE",
    );
  }
  redact(path: string, replacement?: string) {
    return this.client.call<ManagedMemory>(this.base + "/redact", {
      path,
      replacement,
    });
  }
  archive() {
    return this.client.call<Data>(this.base + "/archive", {});
  }
}

export interface TeamManifest {
  instructions?: string;
  knowledge?: string;
  roles: Record<string, { instructions: string; createIssue?: boolean }>;
  maxParallel?: number;
  maxModelCalls?: number;
  timeoutSeconds?: number;
  reviewSeconds?: number;
  approvalSeconds?: number;
}
export class ManagedWorkspace {
  private base: string;
  constructor(
    private client: ManagedAgentClient,
    readonly id: string,
  ) {
    this.base = "/api/workspaces/" + part(id);
  }
  info() {
    return this.client.call<ManagedWorkspaceInfo>(this.base);
  }
  update(name: string, description?: string) {
    return this.client.call<ManagedWorkspaceInfo>(
      this.base,
      { name, description },
      undefined,
      undefined,
      "PATCH",
    );
  }
  private workerPath(name: string) {
    if (!/^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/.test(name))
      throw Error("Invalid Subagent name");
    return "subagents/" + name + ".md";
  }
  putTeam(manifest: TeamManifest) {
    return this.write("team.json", JSON.stringify(manifest, null, 2));
  }
  async subagents() {
    return (await this.files()).files
      .filter((f) => /^subagents\/[A-Za-z0-9_-]+\.md$/.test(f))
      .map((f) => f.slice(10, -3));
  }
  subagent(name: string) {
    return this.read(this.workerPath(name));
  }
  putSubagent(name: string, definition: string) {
    return this.write(this.workerPath(name), definition);
  }
  removeSubagent(name: string) {
    return this.remove(this.workerPath(name));
  }
  files() {
    return this.client.call<{ files: string[] }>(this.base + "/files");
  }
  read(path: string) {
    return this.client.call<{ path: string; content: string }>(
      this.base + "/file?path=" + relative(path),
    );
  }
  write(path: string, content: string) {
    relative(path);
    return this.client.call<{ path: string }>(
      this.base + "/file",
      { path, content },
      undefined,
      undefined,
      "PUT",
    );
  }
  remove(path: string) {
    return this.client.call<void>(
      this.base + "/file?path=" + relative(path),
      undefined,
      undefined,
      undefined,
      "DELETE",
    );
  }
  skills() {
    return this.client.call<ManagedSkill[]>(this.base + "/skills");
  }
  skill(name: string) {
    return this.client.call<ManagedSkill>(this.base + "/skills/" + part(name));
  }
  putSkill(name: string, markdown: string, resources?: Record<string, string>) {
    return this.client.call<ManagedSkill>(
      this.base + "/skills/" + part(name),
      { markdown, resources },
      undefined,
      undefined,
      "PUT",
    );
  }
  removeSkill(name: string) {
    return this.client.call<void>(
      this.base + "/skills/" + part(name),
      undefined,
      undefined,
      undefined,
      "DELETE",
    );
  }
  async tools() {
    const v = await this.client.call<WorkspaceTools>(this.base + "/tools");
    return { tools: v.tools ?? [], mcpServers: v.mcpServers ?? [] };
  }
  setTools({ tools, mcpServers }: WorkspaceTools) {
    return this.client.call<WorkspaceTools>(
      this.base + "/tools",
      { tools, mcpServers },
      undefined,
      undefined,
      "PUT",
    );
  }
  async setMcp(
    server: McpServer,
    policy: "always_ask" | "always_allow" | "deny" = "always_ask",
  ) {
    const { tools, mcpServers } = await this.tools();
    const name = server.name;
    if (!name.trim() || !server.url)
      throw new Fault("MCP", "A server name and URL are required");
    const entry = mcpServers.find((m) => m.name === name);
    const toolset = tools.find(
      (t) => t.type === "mcp_toolset" && t.mcpServerName === name,
    );
    return this.setTools({
      mcpServers: [
        ...mcpServers.filter((m) => m.name !== name),
        { ...entry, ...server },
      ],
      tools: [
        ...tools.filter((t) => t !== toolset),
        {
          ...toolset,
          type: "mcp_toolset",
          mcpServerName: name,
          defaultConfig: {
            ...toolset?.defaultConfig,
            enabled: policy !== "deny",
            permissionPolicy: { type: policy },
          },
        },
      ],
    });
  }
  async removeMcp(name: string) {
    const { tools, mcpServers } = await this.tools();
    return this.setTools({
      mcpServers: mcpServers.filter((m) => m.name !== name),
      tools: tools.filter(
        (t) => t.type !== "mcp_toolset" || t.mcpServerName !== name,
      ),
    });
  }
  publish() {
    return this.client.call<WorkspaceRevision>(this.base + "/publish", {});
  }
  async revisions() {
    return (
      await this.client.call<{ items: WorkspaceRevision[] }>(
        this.base + "/revisions",
      )
    ).items;
  }
}
