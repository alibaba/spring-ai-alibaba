// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.

package product

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"strings"
	"time"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/channels"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store"
	"github.com/google/uuid"
)

const sessionUsage = "请使用 /session 会话ID send 消息、status [任务ID]、approve 任务ID 审批ID 或 reject 任务ID 审批ID。"

// The provider has authenticated the inbound event. Bind to the paired sender,
// never to an ID in the message, and repeat the checks on every persisted phase.
func (s *schedulerRuntime) sharedDM(ctx context.Context, job schedulerJob, v channelJob, p *channels.Provider) (json.RawMessage, bool, error) {
	m := v.Message
	if m.PeerKind != "DIRECT" || s.server.cfg.LocalDev || s.server.cfg.InternalToken == "" {
		return job.Payload, true, nil
	}
	ch, err := s.server.loadChannel(ctx, m.ChannelID)
	if err != nil {
		return nil, false, err
	}
	in := ChannelInbound{ChannelID: m.ChannelID, AccountID: m.AccountID, SenderID: m.SenderID}
	if err = s.server.identityStillBound(ctx, in, ch.OwnerID); err != nil {
		if errors.Is(err, store.ErrNotFound) {
			return job.Payload, true, nil
		}
		return nil, false, err
	}
	ns, _, err := s.server.channelActor(ctx, ch, ch.OwnerID, v.Phase == "")
	if errors.Is(err, store.ErrNotFound) {
		return job.Payload, true, nil
	}
	if err != nil {
		return nil, false, err
	}
	if ns.Kind != "personal" || ns.Owner != ch.OwnerID || (v.OwnerID != "" && v.OwnerID != ch.OwnerID) {
		return job.Payload, true, nil
	}
	v.OwnerID = ch.OwnerID
	to := channels.Address{AccountID: m.AccountID, PeerKind: m.PeerKind, PeerID: m.PeerID, ThreadID: m.ThreadID}
	send := func(text string) (json.RawMessage, bool, error) {
		_, e := p.Send(ctx, to, text, job.ID)
		return job.Payload, e == nil, e
	}
	args := strings.SplitN(strings.TrimSpace(m.Text), " ", 4)
	if len(args) < 3 {
		return send(sessionUsage)
	}
	id, err := uuid.Parse(args[1])
	if err != nil {
		return send(sessionUsage)
	}
	v.SessionID = id.String()
	operation := "observe"
	v.NextDelivery = 0
	payload := map[string]any{}
	switch v.Phase {
	case "":
		switch args[2] {
		case "send":
			if len(args) != 4 || strings.TrimSpace(args[3]) == "" {
				return send(sessionUsage)
			}
			operation = "submit"
			payload["input"] = strings.TrimSpace(args[3])
		case "status":
			if len(args) == 4 {
				payload["runId"] = strings.TrimSpace(args[3])
			}
		case "approve", "reject":
			if len(args) != 4 || len(strings.Fields(args[3])) != 2 {
				return send(sessionUsage)
			}
			fields := strings.Fields(args[3])
			operation = "respond"
			v.TurnID = fields[0]
			payload = map[string]any{"runId": v.TurnID, "interactionId": fields[1], "response": args[2] == "approve"}
		default:
			return send(sessionUsage)
		}
		v.Deadline = time.Now().Add(s.replyTimeout).UnixMilli()
	case "delivery":
		operation = "claimDelivery"
		payload["runId"] = v.TurnID
	case "receipt":
		operation = "ackDelivery"
		payload["runId"] = v.TurnID
		payload["lease"] = v.DeliveryLease
		if v.ProviderReceipt != "" {
			payload["receipt"] = v.ProviderReceipt
		} else if p.Config.Type == "dingtalk" {
			payload["uncertain"] = true
		} else {
			payload["failed"] = true
		}
	case "observe":
		payload["runId"] = v.TurnID
	case "send":
		operation = "authorize"
	default:
		return nil, false, fmt.Errorf("invalid shared channel phase")
	}
	raw, err := s.server.managedRuntimePost(ctx, v.OwnerID, "/internal/platform/sessions/channel", map[string]any{
		"operation": operation, "payload": payload, "context": map[string]any{"version": 1, "permissionExpiresAt": time.Now().Add(15 * time.Second).UnixMilli(),
			"sessionId": v.SessionID, "commandId": job.ID, "user": v.OwnerID, "source": map[string]string{"channel": p.Config.Type, "channelId": m.ChannelID, "subject": m.SenderID, "address": sha256Hex(mustJSON(to))}},
	})
	if err != nil {
		var failure *ManagedServiceError
		if errors.As(err, &failure) && failure.StatusCode >= 400 && failure.StatusCode < 500 && failure.StatusCode != 429 {
			if operation == "ackDelivery" && failure.StatusCode == 409 {
				v.Phase = "delivery"
				v.DeliveryLease = ""
				v.ProviderReceipt = ""
				data, e := json.Marshal(v)
				return data, false, e
			}
			if v.Phase != "" {
				return job.Payload, true, nil
			}
			return send("会话不可用、权限不足或该操作已处理。")
		}
		return nil, false, err
	}
	if operation == "claimDelivery" || operation == "ackDelivery" {
		var row struct {
			ID, RunID, State, Lease, Summary, Link string
			NextAttempt, LeaseUntil                int64
		}
		if err = json.Unmarshal(raw, &row); err != nil || row.RunID != v.TurnID || row.ID == "" {
			return nil, false, fmt.Errorf("invalid channel delivery")
		}
		v.ProviderReceipt = ""
		v.DeliveryLease = ""
		v.Phase = "delivery"
		switch row.State {
		case "DELIVERED", "SUPPRESSED":
			return job.Payload, true, nil
		case "LEASED":
			if row.Lease == "" {
				v.NextDelivery = row.LeaseUntil
				break
			}
			if row.Summary == "" || row.LeaseUntil <= time.Now().UnixMilli() {
				return nil, false, fmt.Errorf("expired or invalid channel lease")
			}
			// Verify the paired recipient again after the internal call. Never cache an output.
			if e := s.server.identityStillBound(ctx, in, v.OwnerID); e != nil {
				if errors.Is(e, store.ErrNotFound) {
					return job.Payload, true, nil
				}
				return nil, false, e
			}
			text := row.Summary + "\n/session " + v.SessionID + " status " + v.TurnID
			if base := strings.TrimRight(os.Getenv("MANAGED_AGENTS_OAUTH_PUBLIC_URL"), "/"); strings.HasPrefix(base, "https://") && strings.HasPrefix(row.Link, "/personal.html?") {
				text += "\n" + base + row.Link
			}
			receipt, e := p.Send(ctx, to, text, row.ID)
			if e == nil {
				v.ProviderReceipt = receipt
			}
			v.DeliveryLease = row.Lease
			v.Phase = "receipt"
		case "FAILED", "UNCERTAIN":
			// Retain the origin and let the owner explicitly release a failed delivery.
			v.NextDelivery = time.Now().Add(time.Minute).UnixMilli()
		case "WAITING":
			if time.Now().UnixMilli() >= v.Deadline {
				v.NextDelivery = time.Now().Add(15 * time.Second).UnixMilli()
			}
		case "RETRY":
			v.NextDelivery = row.NextAttempt
		default:
			return nil, false, fmt.Errorf("unknown channel delivery phase")
		}
		data, e := json.Marshal(v)
		return data, false, e
	}
	if operation == "authorize" {
		return send(v.Reply)
	}
	if operation == "respond" {
		return send("已提交审批决定。")
	}
	var r struct {
		Delivery bool
		RunID    string
		Empty    bool
		Turn     struct{ RunID, Status string }
		Pending  []struct {
			ID   string
			Call struct {
				Name      string
				Arguments struct{ Proposal string }
			}
		}
	}
	if err = json.Unmarshal(raw, &r); err != nil {
		return nil, false, err
	}
	if r.Empty {
		return send("此会话尚无任务。")
	}
	if operation == "submit" {
		if r.RunID == "" {
			return nil, false, fmt.Errorf("missing shared Run receipt")
		}
		v.TurnID = r.RunID
		v.Phase = "observe"
		if r.Delivery {
			v.Phase = "delivery"
		}
	} else {
		if r.Turn.RunID == "" || v.TurnID != "" && r.Turn.RunID != v.TurnID {
			return nil, false, fmt.Errorf("unexpected shared Run")
		}
		v.TurnID = r.Turn.RunID
		if len(r.Pending) > 0 && r.Pending[0].Call.Name == "request_review" {
			review := r.Pending[0]
			v.Reply = fmt.Sprintf("等待审批：%s\n/session %s approve %s %s\n拒绝时把 approve 改为 reject。", review.Call.Arguments.Proposal, v.SessionID, v.TurnID, review.ID)
			v.Phase = "send"
		} else {
			if err = v.observe(raw); err != nil {
				return nil, false, err
			}
			if (args[2] == "status" || time.Now().UnixMilli() >= v.Deadline) && r.Turn.Status != "SUCCEEDED" && r.Turn.Status != "FAILED" && r.Turn.Status != "CANCELLED" {
				v.Reply = fmt.Sprintf("%s · /session %s status %s", r.Turn.Status, v.SessionID, v.TurnID)
				v.Phase = "send"
			}
		}
	}
	data, err := json.Marshal(v)
	return data, false, err
}
