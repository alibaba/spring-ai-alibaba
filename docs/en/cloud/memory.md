---
title: "Cross-session memory"
description: "Maintain personal preferences, bind memory stores and handle version conflicts and deletion."
---

# Cross-session memory

Store enduring preferences in a memory store the agent can access. To resume work, open the [original session](../runtime/sessions.md). Memory, workspace configuration and execution records have separate roles.

## Set personal preferences

The user maintains `profile.md` in the default private store. It allows up to 8192 bytes and loads once when creating a session. Check whether the document exists before creating or updating it.

```bash
agentrt stores
agentrt memory list
printf '%s\n' 'Keep API names unchanged.' > profile.md
agentrt memory put profile.md ./profile.md 0
agentrt memory get profile.md
agentrt memory versions profile.md
```

`0` creates a document only when absent. For edits, use the last observed `headVersion` as the final argument. On conflict, read and merge the other client’s changes. Compare a session created before the edit with one created after it.

## Bind additional stores

```bash
agentrt memory create-store references
agentrt memory bind "$STORE_ID"
agentrt --store "$STORE_ID" memory list
agentrt memory unbind "$STORE_ID" --yes
```

Bindings affect new sessions. On-demand access to other documents depends on mounts and tool grants. Conversations are not automatically copied into long-term memory. The default private store is for its owner’s direct personal sessions. Ordinary shared sessions exclude it.

Unbinding retains documents. `memory delete PATH --version N --yes` removes a document and its version history. Copies may remain in messages, model context or tool receipts.
