// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
package product

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/alibaba/spring-ai-alibaba/cloud-agents/control-plane/v2/internal/channels"
	model "github.com/alibaba/spring-ai-alibaba/cloud-agents/control-plane/v2/internal/controlplane/model"
	"github.com/google/uuid"
)

func TestSharedSessionDirectMessages(t *testing.T) {
	for _, provider := range []string{"feishu", "dingtalk"} {
		t.Run(provider, func(t *testing.T) {
			testPairedDM(t, provider)
		})
	}
}

func testPairedDM(t *testing.T, provider string) {
	s := schedulerFixture(t)
	var sent, submitted, decisions atomic.Int32
	var revoked atomic.Bool
	sid := uuid.NewString()
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.URL.Path, "tenant_access_token") {
			io.WriteString(w, `{"code":0,"tenant_access_token":"test","expire":7200}`)
			return
		}
		if r.URL.Path == "/v1.0/oauth2/accessToken" {
			io.WriteString(w, `{"accessToken":"test","expireIn":7200}`)
			return
		}
		if r.URL.Path != "/internal/platform/sessions/channel" {
			var out struct {
				Content, MsgParam string
				UserIds           []string
				ChatID            string `json:"receive_id"`
			}
			if err := json.NewDecoder(r.Body).Decode(&out); err != nil {
				t.Error(err)
			}
			if provider == "dingtalk" {
				if len(out.UserIds) != 1 || out.UserIds[0] != "dm" || r.URL.Path != "/v1.0/robot/oToMessages/batchSend" {
					t.Error("unexpected DingTalk recipient")
				}
				out.Content = out.MsgParam
			} else if out.ChatID != "dm" {
				t.Error("unexpected Feishu recipient")
			}
			if !strings.Contains(out.Content, "shared result") && !strings.Contains(out.Content, "审批决定") && !strings.Contains(out.Content, "/session "+sid+" approve run1 interaction1") {
				t.Error("unexpected delivery", out)
			}
			sent.Add(1)
			io.WriteString(w, `{"code":0,"data":{"message_id":"reply"},"processQueryKey":"reply"}`)
			return
		}
		var in struct {
			Operation string
			Context   struct {
				User, SessionID, CommandID string
				Source                     struct{ Channel, Subject string }
			}
			Payload struct {
				Input, RunID, InteractionID string
				Response                    bool
			}
		}
		if json.NewDecoder(r.Body).Decode(&in) != nil || in.Context.User != "owner" || in.Context.SessionID != sid || in.Context.CommandID == "" || in.Context.Source.Subject != "human" || in.Context.Source.Channel != provider || r.Header.Get("X-Managed-Agents-Internal-Token") != s.cfg.InternalToken {
			t.Error("wrong channel authority")
		}
		switch in.Operation {
		case "submit":
			submitted.Add(1)
			if in.Payload.Input != "hello world" {
				t.Error("message changed")
			}
			io.WriteString(w, `{"runId":"run1"}`)
		case "observe":
			if in.Payload.RunID == "" {
				io.WriteString(w, `{"turn":{"runId":"run1","status":"WAITING"},"pending":[{"id":"interaction1","call":{"name":"request_review","arguments":{"proposal":"Review this"}}}]}`)
				return
			}
			io.WriteString(w, `{"turn":{"runId":"run1","status":"SUCCEEDED","output":{"text":"shared result"}}}`)
		case "authorize":
			if revoked.Load() {
				http.Error(w, "revoked", 403)
				return
			}
			io.WriteString(w, `{"ok":true}`)
		case "respond":
			if in.Payload.RunID != "run1" || in.Payload.InteractionID != "interaction1" || !in.Payload.Response {
				t.Error("wrong approval")
			}
			decisions.Add(1)
			io.WriteString(w, `{"ok":true}`)
		default:
			t.Error("unexpected action", in.Operation)
		}
	}))
	defer remote.Close()
	s.cfg.AgentServiceURL = remote.URL
	s.cfg.LocalDev = false
	resourceSQL(t, s, `UPDATE channels SET properties_json=$1,type=$2 WHERE channel_id='channel'`, mustJSON(map[string]string{"appId": "app", "appSecret": "secret", "verificationToken": "verified", "apiBase": remote.URL, "appKey": "org", "robotCode": "robot"}), provider)
	resourceSQL(t, s, `INSERT INTO users(user_id,username,password_hash,created_at) VALUES('owner','owner','unused',1)`)
	resourceSQL(t, s, `INSERT INTO channel_identities(channel_id,account_id,sender_id,user_id) VALUES('channel','org','human','owner')`)
	s.SetChannelWorkRuntime(&ChannelWorkRuntime{Namespace: func(context.Context, string) (*model.Namespace, error) {
		return &model.Namespace{Kind: "personal", Owner: "owner"}, nil
	}})
	run := func(peer, sender, command string) {
		t.Helper()
		msg := channels.Message{ChannelID: "channel", ProviderType: provider, AccountID: "org", SenderID: sender, PeerKind: peer, PeerID: "dm", MessageID: uuid.NewString(), Text: "/session " + sid + " " + command}
		job := schedulerJob{ID: "channel:" + msg.MessageID, Kind: "channel", Payload: json.RawMessage(mustJSON(channelJob{Message: msg}))}
		for i := 0; i < 4; i++ {
			data, done, err := newSchedulerRuntime(s).stepJob(t.Context(), job)
			if err != nil {
				t.Fatal(err)
			}
			if done {
				return
			}
			job.Payload = data
		}
		t.Fatal("job did not terminate")
	}
	run("GROUP", "human", "send hello world")
	run("DIRECT", "other", "send hello world")
	run("DIRECT", "human", "send hello world")
	run("DIRECT", "human", "status")
	run("DIRECT", "human", "approve run1 interaction1")
	revoked.Store(true)
	run("DIRECT", "human", "status run1")
	if sent.Load() != 3 || submitted.Load() != 1 || decisions.Load() != 1 {
		t.Fatalf("sent %d submitted %d decisions %d", sent.Load(), submitted.Load(), decisions.Load())
	}
}

// TestDurableDirectDelivery keeps both ends on loopback. A local native-stack
// run can supply a fresh test session to exercise the real Java inbox and leases.
func TestDurableDirectDelivery(t *testing.T) {
	s := schedulerFixture(t)
	sid := os.Getenv("AGENTRT_TEST_DM_SESSION")
	live := sid != ""
	owner := "owner"
	if live {
		if _, err := uuid.Parse(sid); err != nil {
			t.Fatal(err)
		}
		owner = os.Getenv("AGENTRT_TEST_DM_USER")
		if owner == "" {
			t.Fatal("missing local test owner")
		}
	} else {
		sid = uuid.NewString()
	}
	t.Setenv("MANAGED_AGENTS_OAUTH_PUBLIC_URL", "https://test.invalid")
	var submitted, claims, sends, acks atomic.Int32
	var firstID atomic.Value
	remote := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.Contains(r.URL.Path, "tenant_access_token") {
			io.WriteString(w, `{"code":0,"tenant_access_token":"test","expire":7200}`)
			return
		}
		if r.URL.Path != "/internal/platform/sessions/channel" {
			var m struct {
				UUID, Content string
				Target        string `json:"receive_id"`
			}
			if err := json.NewDecoder(r.Body).Decode(&m); err != nil {
				t.Error(err)
			}
			if m.UUID == "" || m.Target != "dm" || !strings.Contains(m.Content, "/session "+sid+" status ") || !strings.Contains(m.Content, "https://test.invalid/personal.html") || strings.Contains(m.Content, "marker") || strings.Contains(m.Content, "team-agent-probe") {
				t.Error("unexpected provider payload")
			}
			if sends.Add(1) == 1 {
				firstID.Store(m.UUID)
				http.Error(w, "unavailable", 503)
				return
			}
			if m.UUID != firstID.Load() {
				t.Error("changed provider deduplication key")
			}
			io.WriteString(w, `{"code":0,"data":{"message_id":"remote-42"}}`)
			return
		}
		data, _ := io.ReadAll(r.Body)
		var cmd struct {
			Operation string
			Payload   struct {
				Lease, Receipt string
				Failed         bool
			}
		}
		if json.Unmarshal(data, &cmd) != nil {
			t.Error("bad bridge request")
			return
		}
		var response string
		switch cmd.Operation {
		case "submit":
			submitted.Add(1)
			response = `{"runId":"run","delivery":true}`
		case "claimDelivery":
			n := claims.Add(1)
			response = `{"id":"stable","runId":"run","state":"WAITING"}`
			if n > 1 {
				response = `{"id":"stable","runId":"run","state":"LEASED","lease":"token","leaseUntil":4102444800000,"summary":"complete","link":"/personal.html?session=test"}`
			}
		case "ackDelivery":
			if cmd.Payload.Lease == "" {
				t.Error("lease lost")
			}
			if acks.Add(1) == 1 {
				if !cmd.Payload.Failed {
					t.Error("send failure was ignored")
				}
				response = `{"id":"stable","runId":"run","state":"RETRY"}`
			} else {
				if cmd.Payload.Receipt != "remote-42" {
					t.Error("lost provider receipt")
				}
				response = `{"id":"stable","runId":"run","state":"DELIVERED"}`
			}
		default:
			t.Error("unexpected action", cmd.Operation)
		}
		if live {
			call := exec.CommandContext(r.Context(), "docker", "exec", "-i", "agentrt-native-agent-service-1", "sh", "-c", `curl -fsS -H "Content-Type: application/json" -H "X-Managed-Agents-Internal-Token: $MANAGED_AGENTS_INTERNAL_TOKEN" --data-binary @- http://127.0.0.1:8084/internal/platform/sessions/channel`)
			call.Stdin = bytes.NewReader(data)
			out, err := call.Output()
			if err != nil {
				t.Error("local bridge", cmd.Operation, err)
				http.Error(w, "bridge", 500)
				return
			}
			w.Write(out)
			return
		}
		io.WriteString(w, response)
	}))
	defer remote.Close()
	s.cfg.AgentServiceURL = remote.URL
	s.cfg.LocalDev = false
	resourceSQL(t, s, `INSERT INTO users(user_id,username,password_hash,created_at) VALUES($1,'local-dm','unused',1)`, owner)
	resourceSQL(t, s, `UPDATE channels SET owner_id=$1,properties_json=$2 WHERE channel_id='channel'`, owner, mustJSON(map[string]string{"appId": "app", "appSecret": "secret", "verificationToken": "verified", "apiBase": remote.URL}))
	resourceSQL(t, s, `INSERT INTO channel_identities(channel_id,account_id,sender_id,user_id) VALUES('channel','org','human',$1)`, owner)
	s.SetChannelWorkRuntime(&ChannelWorkRuntime{Namespace: func(context.Context, string) (*model.Namespace, error) {
		return &model.Namespace{Kind: "personal", Owner: owner}, nil
	}})
	msg := channels.Message{ChannelID: "channel", ProviderType: "feishu", AccountID: "org", SenderID: "human", PeerKind: "DIRECT", PeerID: "dm", MessageID: "external-1", Text: "/session " + sid + " send team-agent-probe"}
	ctx := t.Context()
	for range 2 {
		if err := s.scheduler.accept(ctx, msg); err != nil {
			t.Fatal(err)
		}
	}
	for range 100 {
		// A replacement replica must resume the last committed phase.
		worker := newSchedulerRuntime(s)
		resourceSQL(t, s, `UPDATE scheduler_jobs SET next_attempt=now() WHERE state='pending'`)
		job, err := worker.claimJob(ctx)
		if err != nil {
			t.Fatal(err)
		}
		if err = worker.advanceClaimedJob(ctx, job); err != nil {
			t.Fatal(err)
		}
		var state string
		if err = s.db.Pool.QueryRow(ctx, "SELECT state FROM scheduler_jobs WHERE id=$1", job.ID).Scan(&state); err != nil {
			t.Fatal(err)
		}
		if state == "done" {
			break
		}
		if live {
			time.Sleep(300 * time.Millisecond)
		}
	}
	if submitted.Load() != 1 || sends.Load() != 2 || acks.Load() != 2 || claims.Load() < 3 {
		t.Fatalf("submissions=%d claims=%d sends=%d acks=%d", submitted.Load(), claims.Load(), sends.Load(), acks.Load())
	}
}
