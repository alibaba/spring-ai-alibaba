---
title: "Shared sessions and team permissions"
description: "Assign viewer, contributor and approver roles, publish team resources and inspect evidence for business writes."
---

# Shared sessions and team permissions

One person switching devices can simply reopen the session. To invite others, choose an appropriate sharing boundary first. Personal conversations cannot be converted into shared sessions.

| Session | Create with | Available context |
| --- | --- | --- |
| Personal | `agentrt new` | Bound workspace, memory, tools and optional personal device |
| Shared | `agentrt new "Discussion" --shared` | Empty history, selected model and only `request_review`. Confirming a proposal has no business effect |
| Team | `agentrt new "Team" --team` | Explicitly published team instructions, knowledge and roles |

## Give participants distinct roles

The owner manages members, channels and tasks. A `viewer` reads and subscribes. A `contributor` can also submit and steer. An `approver` reads and decides pending requests. Only one decision takes effect for an item, even with simultaneous responses. Each participant uses a separate account.

The owner assigns roles and expiry in [collaboration and approvals](../sdk/collaboration.md). Both shared and team sessions require individual grants. The platform checks the current participant without borrowing the owner’s private credentials.

## Enable controlled team actions

Publish `team.json` in the selected agent’s workspace. Ordinary shared sessions omit private memory, history, skills, MCP, devices and credentials. Include only material that team members may access in the team file.

```json
{
  "instructions": "Delegate checks and review, then summarize both results.",
  "knowledge": "Check the change and its rollback plan.",
  "roles": {
    "research": { "instructions": "Check the shared requirements." },
    "review": { "instructions": "Propose a review issue.", "createIssue": true }
  },
  "maxParallel": 2,
  "maxModelCalls": 20,
  "timeoutSeconds": 3600,
  "reviewSeconds": 5,
  "approvalSeconds": 600
}
```

```bash
agentrt workspace write team.json ./team.json
agentrt workspace apply
agentrt new "Team review" --team
agentrt invite "$REVIEWER" approver
agentrt send "team-agent-probe"
agentrt tasks
agentrt team-audit
```

`team-agent-probe` uses the development fixture. Only roles with `createIssue` may propose issues. An approver reviews the task tree, and the platform rechecks authorization before writing. Inspect actors, decisions and issue IDs with `team-audit`. Issues stay in the owner’s space. Shared session access does not grant issue management.

## Team budgets and recovery

`maxParallel` limits concurrent branches. The parent, children and branch retries share `maxModelCalls`. If two branches request the last remaining call, only one receives it. `timeoutSeconds` limits the overall task. Approvals must also remain valid.

Use the [task tree](tasks.md) to distinguish failures, pending approvals and unknown outcomes. Retry only an eligible failed branch and retain successful results. Verify uncertain writes before acting. After revocation, the platform can reconcile a cancellation that already happened without dispatching new operations.
