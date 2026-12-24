---
title: "Workspaces, skills and MCP"
description: "Edit drafts, publish revisions and bind instructions, skills and tool policies to new sessions."
---

# Workspaces, skills and MCP

A workspace holds instructions, roles and tool settings. A personal or team space controls resource access. A sandbox executes code and file operations. These answer three separate questions about configuration, access and execution location.

## Edit a draft

Check the selected agent’s workspace with `agentrt workspace show`. Use `--workspace ID` to select a particular draft. Prepare `AGENTS.md` and `review/SKILL.md` locally. The latter can look like this.

```markdown
---
name: review
description: Review a proposed change and identify missing evidence.
---
Summarize the change, then list the checks that still need evidence.
```

```bash
agentrt workspace write AGENTS.md ./AGENTS.md
agentrt skill put review ./review/SKILL.md
agentrt skill list
agentrt mcp set docs "$MCP_URL"
agentrt mcp list
agentrt workspace tools
```

Set `MCP_URL` to a service reachable from the platform. Skip the MCP commands if unnecessary. New MCP connections ask on each invocation by default. Use `--allow` only for operations approved for unattended use. Configure sandbox command and file permissions separately.

## Publish and adopt

```bash
agentrt workspace publish
agentrt workspace revisions
agentrt workspace adopt "$REVISION"
agentrt agent tools
agentrt new "Check workspace"
```

`publish` creates a revision and `adopt` updates the agent binding. Use `agentrt workspace apply` to do both. If old tools still appear, check the agent and revision, then start a new session. To roll back, adopt a known good revision again.

Existing sessions and resumed tasks use their original revision. When removing access, also update the corresponding authorization policy. To configure separate roles, see [subtasks](tasks.md).
