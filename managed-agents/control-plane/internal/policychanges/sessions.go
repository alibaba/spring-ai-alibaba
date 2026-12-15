// Copyright 2024-2026 the original author or authors.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package policychanges

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"log/slog"
	"os"
	"sync"
	"time"

	mq "github.com/apache/rocketmq-clients/golang/v5"
	"github.com/apache/rocketmq-clients/golang/v5/credentials"
)

var disableTLS sync.Once

func verifySession(wire []byte, key string) ([]byte, error) {
	if len(wire) <= 65 || wire[64] != '\n' || key == "" {
		return nil, errors.New("invalid session envelope")
	}
	sig, err := hex.DecodeString(string(wire[:64]))
	if err != nil {
		return nil, err
	}
	mac := hmac.New(sha256.New, []byte(key))
	mac.Write([]byte("managed-session-v1\n"))
	mac.Write(wire[65:])
	if !hmac.Equal(sig, mac.Sum(nil)) {
		return nil, errors.New("invalid session signature")
	}
	return wire[65:], nil
}

// Separate domain and subscription from resource grants. Ack only after the
// index update commits, including harmless older revisions and duplicate events.
func ConsumeSessions(ctx context.Context, key string, apply func(context.Context, []byte) error) {
	ns := os.Getenv("MANAGED_DURABLE_MQ_NAMESPACE")
	if ns == "" {
		ns = "managed"
	}
	if key == "" {
		slog.Error("missing session projection signing key")
		return
	}
	disableTLS.Do(func() { mq.EnableSsl = false })
	for ctx.Err() == nil {
		consumer, err := mq.NewPushConsumer(&mq.Config{
			Endpoint: os.Getenv("MANAGED_DURABLE_MQ_ENDPOINT"), ConsumerGroup: ns + "-session-index",
			Credentials: &credentials.SessionCredentials{AccessKey: os.Getenv("MANAGED_DURABLE_MQ_ACCESS_KEY"), AccessSecret: os.Getenv("MANAGED_DURABLE_MQ_SECRET_KEY")}},
			mq.WithPushSubscriptionExpressions(map[string]*mq.FilterExpression{ns + "-session-changes": mq.SUB_ALL}),
			mq.WithPushMessageListener(&mq.FuncMessageListener{Consume: func(msg *mq.MessageView) mq.ConsumerResult {
				payload, e := verifySession(msg.GetBody(), key)
				if e != nil {
					slog.Warn("invalid session projection envelope")
					return mq.FAILURE
				}
				deadline, cancel := context.WithTimeout(ctx, 5*time.Second)
				defer cancel()
				if e = apply(deadline, payload); e != nil {
					slog.Warn("session index delivery pending", "error", e)
					return mq.FAILURE
				}
				return mq.SUCCESS
			}}))
		if err == nil {
			if err = consumer.Start(); err == nil {
				<-ctx.Done()
				consumer.GracefulStop()
				return
			}
			consumer.GracefulStop()
		}
		slog.Warn("session index subscription pending", "error", err)
		select {
		case <-ctx.Done():
			return
		case <-time.After(5 * time.Second):
		}
	}
}
