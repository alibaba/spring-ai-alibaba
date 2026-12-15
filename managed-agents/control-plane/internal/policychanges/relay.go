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
	"encoding/json"
	"errors"
	"log/slog"
	"os"
	"time"

	mq "github.com/apache/rocketmq-clients/golang/v5"
	"github.com/apache/rocketmq-clients/golang/v5/credentials"
)

// Both outboxes use renewable delivery by lease expiry. A crash after Send can
// duplicate a batch, so consumers compare revisions or re-read the current ACL.
func publish(ctx context.Context, repo Repository, key string, schedule func(context.Context, []Change) error, send func(context.Context, []byte) error) error {
	ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	batch, err := repo.Claim(ctx, time.Now(), time.Minute, 100)
	if err != nil || len(batch) == 0 {
		return err
	}
	if schedule != nil {
		if err = schedule(ctx, batch); err != nil {
			return err
		}
	}
	if err = signed(ctx, batch, key, send); err != nil {
		return err
	}
	for _, row := range batch {
		if err = repo.Acknowledge(ctx, row.ID, row.ClaimToken); err != nil {
			return err
		}
	}
	return nil
}

func signed(ctx context.Context, batch []Change, key string, send func(context.Context, []byte) error) error {
	data, err := json.Marshal(batch)
	if err != nil {
		return err
	}
	mac := hmac.New(sha256.New, []byte(key))
	mac.Write([]byte("managed-platform-v1\n"))
	mac.Write(data)
	wire := append([]byte(hex.EncodeToString(mac.Sum(nil))+"\n"), data...)
	if err = send(ctx, wire); err != nil {
		return err
	}
	return nil
}

type Projector interface {
	SchedulePolicies(context.Context, []Change) error
	PushPolicies(context.Context, func([]Change) error) error
}

func Relay(ctx context.Context, key string, projector Projector, repos ...Repository) {
	ns := os.Getenv("MANAGED_DURABLE_MQ_NAMESPACE")
	if ns == "" {
		ns = "managed"
	}
	topic := ns + "-platform-changes"
	if key == "" {
		slog.Error("missing platform projection signing key")
		return
	}
	disableTLS.Do(func() { mq.EnableSsl = false })
	for ctx.Err() == nil {
		producer, err := mq.NewProducer(&mq.Config{Endpoint: os.Getenv("MANAGED_DURABLE_MQ_ENDPOINT"),
			Credentials: &credentials.SessionCredentials{AccessKey: os.Getenv("MANAGED_DURABLE_MQ_ACCESS_KEY"), AccessSecret: os.Getenv("MANAGED_DURABLE_MQ_SECRET_KEY")}}, mq.WithTopics(topic))
		if err == nil {
			err = producer.Start()
			if err == nil {
				defer producer.GracefulStop()
				ticker := time.NewTicker(time.Second)
				defer ticker.Stop()
				for {
					select {
					case <-ctx.Done():
						return
					case <-ticker.C:
						send := func(ctx context.Context, data []byte) error {
							receipts, e := producer.Send(ctx, &mq.Message{Topic: topic, Body: data})
							if e == nil && len(receipts) == 0 {
								return errors.New("missing RocketMQ receipt")
							}
							return e
						}
						for _, repo := range repos {
							err = publish(ctx, repo, key, projector.SchedulePolicies, send)

							if err != nil && ctx.Err() == nil {
								slog.Warn("platform change delivery pending", "error", err)
							}
						}
						pass, cancel := context.WithTimeout(ctx, 10*time.Second)
						err = projector.PushPolicies(pass, func(batch []Change) error { return signed(pass, batch, key, send) })
						cancel()
						if err != nil && ctx.Err() == nil {
							slog.Warn("policy push pending", "error", err)
						}

					}
				}
			}
			producer.GracefulStop()
		}
		slog.Warn("platform relay waiting for RocketMQ", "error", err)
		select {
		case <-ctx.Done():
			return
		case <-time.After(5 * time.Second):
		}
	}
}
