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

package postgres_test

import (
	"context"
	"fmt"
	"net/url"
	"os"
	"testing"
	"time"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store"
	_ "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store/postgres"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/store/storetest"
	"github.com/jackc/pgx/v5"
)

func TestPostgresStore(t *testing.T) {
	dsn := os.Getenv("CONTROL_PLANE_TEST_POSTGRES_DSN")
	if dsn == "" {
		t.Skip("CONTROL_PLANE_TEST_POSTGRES_DSN not set; skipping postgres store tests")
	}
	// Other integration packages enqueue durable outbox events. Keep this suite
	// isolated so Claim's bounded batch does not fill with unrelated test work.
	ctx := context.Background()
	conn, err := pgx.Connect(ctx, dsn)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close(ctx)
	schema := fmt.Sprintf("store_suite_%x", time.Now().UnixNano())
	quoted := pgx.Identifier{schema}.Sanitize()
	if _, err := conn.Exec(ctx, "CREATE SCHEMA "+quoted); err != nil {
		t.Fatal(err)
	}
	defer conn.Exec(ctx, "DROP SCHEMA "+quoted+" CASCADE")
	u, err := url.Parse(dsn)
	if err != nil || (u.Scheme != "postgres" && u.Scheme != "postgresql") {
		t.Fatal("CONTROL_PLANE_TEST_POSTGRES_DSN must be a PostgreSQL URL")
	}
	query := u.Query()
	query.Set("search_path", schema)
	u.RawQuery = query.Encode()
	dsn = u.String()
	s, err := store.Open(context.Background(), store.Config{
		Driver:      store.DriverPostgres,
		PostgresDSN: dsn,
		Retention:   store.DefaultRetention(),
	})
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	storetest.RunSuite(t, s)
}
