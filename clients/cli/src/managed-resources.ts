import { type ManagedAgentClient } from "@agentrt/agent-sdk";
import { readFileSync } from "node:fs";

type Selection = {
  agent?: string;
  store?: string;
  workspace?: string;
  model?: string;
  environment?: string;
  allow?: boolean;
  version?: string;
  yes?: boolean;
};
export function integer(value: string | undefined, name: string) {
  if (!value || !/^\d+$/.test(value) || !Number.isSafeInteger(Number(value)))
    throw Error("Expected nonnegative integer " + name);
  return Number(value);
}
export const resourceCommands = new Set([
  "init",
  "agent",
  "versions",
  "stores",
  "memory",
  "workspaces",
  "workspace",
  "subagent",
  "skill",
  "mcp",
]);
export async function resources(
  client: ManagedAgentClient,
  cmd: string,
  args: string[],
  v: Selection,
) {
  const [op, a, b, d] = args;
  const need = (x: string | undefined, name: string) => {
    if (!x) throw Error("Missing " + name);
    return x;
  };
  const content = (path: string) => readFileSync(need(path, "file"), "utf8");
  const confirmed = () => {
    if (!v.yes) throw Error("Confirm with --yes");
  };
  if (cmd === "init")
    return client.ensurePersonalAgent({
      name: args.join(" "),
      model: v.model,
      environmentId: v.environment,
    });
  if (cmd === "stores") return client.stores();
  if (cmd === "workspaces") return client.workspaces();
  if (cmd === "workspace" && op === "create")
    return client.createWorkspace(need(a, "name"));
  if (cmd === "memory" && op === "create-store")
    return client.createStore(need(a, "name"));
  const agent = need(
    v.agent || process.env.AGENTRT_AGENT || (await client.defaultAgent())?.id,
    "--agent ID",
  );
  if (cmd === "versions")
    return op
      ? client.agentVersion(agent, integer(op, "version"))
      : client.agentVersions(agent);
  const def = await client.definition(agent);
  if (cmd === "agent") {
    if (!op || op === "show") return def;
    if (op === "tools") return client.activeTools(agent);
    if (op === "update") {
      const patch = JSON.parse(content(a));
      if (!Number.isSafeInteger(patch.version))
        throw Error("Include expected definition version");
      if (def.workspaceBinding && "system" in patch && !patch.workspaceBinding)
        patch.workspaceBinding = {
          ...def.workspaceBinding,
          instructions: patch.system,
        };
      return client.updateDefinition(agent, { ...def, ...patch });
    }
  }
  if (cmd === "memory") {
    const store = v.store || def.defaultMemoryStoreIds?.[0];
    if (op === "bind") {
      const id = need(a, "store ID");
      await client.memory(id).info();
      return client.updateDefinition(agent, {
        ...def,
        defaultMemoryStoreIds: [
          ...new Set([...(def.defaultMemoryStoreIds || []), id]),
        ],
      });
    }
    if (op === "unbind") {
      confirmed();
      return client.updateDefinition(agent, {
        ...def,
        defaultMemoryStoreIds: (def.defaultMemoryStoreIds || []).filter(
          (s) => s !== need(a, "store ID"),
        ),
      });
    }
    const m = client.memory(need(store, "--store ID"));
    if (!op || op === "list") return m.list();
    const path = need(a, "path");
    if (op === "get") return m.get(path);
    if (op === "versions") return m.versions(path);
    if (op === "put")
      return m.put(
        path,
        content(b),
        integer(v.version ?? d, "expected version (0 for new)"),
      );
    if (op === "delete") {
      confirmed();
      await m.delete(
        path,
        v.version
          ? integer(v.version, "version")
          : (await m.get(path)).headVersion,
      );
      return { deleted: path };
    }
    if (op === "redact") {
      confirmed();
      return m.redact(path, b);
    }
  }
  if (cmd === "mcp" && op === "catalog") return client.mcpCatalog(agent);
  const w = client.workspace(
    need(v.workspace || def.workspaceId, "--workspace ID"),
  );
  if (cmd === "subagent") {
    if (!op || op === "list") return w.subagents();
    const name = need(a, "subagent name");
    if (op === "get") return w.subagent(name);
    if (op === "put") return w.putSubagent(name, content(b));
    if (op === "remove") {
      confirmed();
      await w.removeSubagent(name);
      return { removed: name };
    }
    throw Error("Use subagent list, get, put or remove");
  }
  if (cmd === "workspace") {
    switch (op ?? "show") {
      case "show":
        return w.info();
      case "files":
        return w.files();
      case "read":
        return w.read(need(a, "path"));
      case "write":
        return w.write(need(a, "path"), content(b));
      case "remove":
        confirmed();
        await w.remove(need(a, "path"));
        return { removed: a };
      case "revisions":
        return w.revisions();
      case "publish":
        return w.publish();
      case "adopt":
        return client.adoptWorkspace(
          agent,
          w.id,
          integer(a, "revision"),
          v.version ? integer(v.version, "version") : def.version,
        );
      case "apply":
        return client.adoptWorkspace(
          agent,
          w.id,
          (await w.publish()).version,
          def.version,
        );
      case "tools":
        return w.tools();
      case "set-tools":
        return w.setTools(JSON.parse(content(a)));
    }
  }
  if (cmd === "skill") {
    if (!op || op === "list") return w.skills();
    if (op === "get") return w.skill(need(a, "name"));
    if (op === "put")
      return w.putSkill(
        need(a, "name"),
        content(b),
        d ? JSON.parse(content(d)) : undefined,
      );
    if (op === "remove") {
      confirmed();
      await w.removeSkill(need(a, "name"));
      return { removed: a };
    }
  }
  if (cmd === "mcp") {
    if (!op || op === "list") return (await w.tools()).mcpServers;
    if (op === "set")
      return w.setMcp(
        { name: need(a, "name"), url: need(b, "URL"), transport: "http" },
        v.allow ? "always_allow" : "always_ask",
      );
    if (op === "remove") {
      confirmed();
      return w.removeMcp(need(a, "name"));
    }
  }
  throw Error("Unknown action. Use --help");
}
