---
title: "Channels and result delivery"
description: "Submit via direct messages or a custom channel and handle duplicates, delivery receipts and uncertain outcomes."
---

# Channels and result delivery

People can start a task in one channel, approve in another and receive status in the original channel. **Task completion and notification delivery are separate outcomes.** Read the first from the session and verify the second with a delivery receipt.

To find unread work or respond to an approval, use the [inbox](../sdk/inbox.md).

## DingTalk and Feishu direct messages

Configure a channel and message receiver in the personal space. Generate a binding code and send `/bind CODE` in a direct message from your own account. Each participant needs an individual binding and session access. Group chats, unauthenticated deployments and unbound senders cannot use these operations.

```text
/session SESSION_ID send Check progress
/session SESSION_ID status RUN_ID
/session SESSION_ID approve RUN_ID INTERACTION_ID
/session SESSION_ID reject RUN_ID INTERACTION_ID
```

External reminders include status, identifiers and lookup instructions. Opening details requires platform authorization. Review the target and arguments in the task center before approval.

## Custom channels

As owner, bind a specific sender and protect credentials in the output file. A relay should verify the source before submitting with the bound sender identity and channel message ID.

```bash
agentrt channel connect inbox sender_42 --out "$HOME/inbox.json"
agentrt channel send "$HOME/inbox.json" sender_42 msg_1 "Check progress"
agentrt channel status "$HOME/inbox.json"
agentrt channel watch "$HOME/inbox.json"
```

Reuse the binding, message ID and original text on retries. A custom sender can acquire a lease with `claimDelivery`, send with a stable delivery ID and acknowledge the provider receipt with `ackDelivery`.

## Troubleshoot missing notifications

Inspect the channel, attempt count and receipt with `agentrt --session "$SESSION_ID" deliveries`.

| Delivery state | Next action |
| --- | --- |
| `WAITING` / `LEASED` | Wait for the task or current sender. Avoid concurrent sends |
| `RETRY` | Claim again at `nextAttempt` |
| `UNCERTAIN` / `FAILED` | Verify with the provider. If necessary the owner can run `agentrt retry-delivery "$RUN_ID" --yes` |
| `DELIVERED` / `SUPPRESSED` | Stop polling |

Redelivery uses an existing result. Resubmitting user input could start a new execution.
