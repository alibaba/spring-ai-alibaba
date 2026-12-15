// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
package product

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"strings"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5"
)

const durableMemorySQL = `CREATE TABLE IF NOT EXISTS cp.durable_memory_receipts (
    owner_id TEXT NOT NULL, session_key TEXT NOT NULL, execution_id TEXT NOT NULL,
    request_hash TEXT NOT NULL, result_json TEXT NOT NULL,
    PRIMARY KEY(owner_id, session_key, execution_id));`

type durableMemoryArgs struct {
	StoreID         string `json:"storeId"`
	Operation       string `json:"operation"`
	Path            string `json:"path,omitempty"`
	Content         string `json:"content,omitempty"`
	ExpectedVersion *int   `json:"expectedVersion,omitempty"`
	After           string `json:"after,omitempty"`
}
type durableMemoryCall struct {
	Action      string            `json:"action"`
	Session     string            `json:"session"`
	ExecutionID string            `json:"executionId"`
	Arguments   durableMemoryArgs `json:"arguments"`
}

// Only Agent Service may call this authenticated resource API, after verifying the durable intent
// and its frozen mount membership. Effects and replay receipts share the same PostgreSQL commit.
func (s *Server) durableMemory(c *gin.Context) {
	owner, environment := c.GetHeader("X-Managed-Agents-Internal-User"), c.GetHeader("X-Managed-Agents-Internal-Environment")
	if owner == "" || currentUserID(c) != owner || environment == "" {
		writeErr(c, http.StatusForbidden, "resource owner and environment required")
		return
	}
	var call durableMemoryCall
	decoder := json.NewDecoder(http.MaxBytesReader(c.Writer, c.Request.Body, 2<<20))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&call) != nil || call.Session == "" || call.ExecutionID == "" || len(call.Session) > 1024 || len(call.ExecutionID) > 256 {
		writeErr(c, http.StatusBadRequest, "invalid memory execution")
		return
	}
	a := call.Arguments
	if call.Action != "start" && call.Action != "query" && call.Action != "cancel" {
		writeErr(c, http.StatusBadRequest, "invalid execution action")
		return
	}
	if a.StoreID == "" || len(a.Content) > 1<<20 || len(a.Path) > 1024 || strings.ContainsRune(a.Path, 0) ||
		(a.Operation != "get" && a.Operation != "search" && a.Operation != "put" && a.Operation != "delete") ||
		a.Operation != "search" && a.Path == "" ||
		(a.Operation == "put" || a.Operation == "delete") && (a.ExpectedVersion == nil || *a.ExpectedVersion < 0) {
		writeErr(c, http.StatusBadRequest, "invalid memory operation or expectedVersion")
		return
	}
	ctx := c.Request.Context()
	tx, err := s.db.Pool.Begin(ctx)
	if err != nil {
		writeErr(c, 503, "memory unavailable")
		return
	}
	defer tx.Rollback(ctx)
	fail := func(err error) { writeErr(c, 503, "memory transaction unavailable") }
	key := mustJSON([]string{owner, call.Session, call.ExecutionID})
	if _, err = tx.Exec(ctx, `SELECT pg_advisory_xact_lock(hashtextextended($1,0))`, "memory-execution:"+key); err != nil {
		fail(err)
		return
	}
	digest := fmt.Sprintf("%x", sha256.Sum256([]byte(mustJSON([]any{environment, a}))))
	var priorHash, prior string
	err = tx.QueryRow(ctx, `SELECT request_hash,result_json FROM durable_memory_receipts WHERE owner_id=$1 AND session_key=$2 AND execution_id=$3`, owner, call.Session, call.ExecutionID).Scan(&priorHash, &prior)
	if err == nil {
		if priorHash != digest {
			writeErr(c, 409, "execution identity already used")
			return
		}
		c.Data(200, "application/json", []byte(prior))
		return
	}
	if !errors.Is(err, pgx.ErrNoRows) {
		fail(err)
		return
	}
	if call.Action == "query" {
		c.JSON(200, gin.H{"state": "NOT_FOUND"})
		return
	}
	result := gin.H{"state": "CANCELLED"}
	if call.Action == "start" {
		// Lock live policies until the resource write commits. Revocation races serialize here.
		var ignored, config string
		err = tx.QueryRow(ctx, `SELECT store_id FROM memory_stores WHERE store_id=$1 AND owner_id=$2 AND archived_at IS NULL FOR SHARE`, a.StoreID, owner).Scan(&ignored)
		if errors.Is(err, pgx.ErrNoRows) {
			writeErr(c, 404, "memory store unavailable")
			return
		}
		if err != nil {
			fail(err)
			return
		}
		err = tx.QueryRow(ctx, `SELECT COALESCE(config_json,'{}') FROM environments WHERE environment_id=$1 AND owner_id=$2 AND archived_at IS NULL FOR SHARE`, environment, owner).Scan(&config)
		if errors.Is(err, pgx.ErrNoRows) {
			writeErr(c, 409, "environment unavailable")
			return
		}
		if err != nil {
			fail(err)
			return
		}
		var policy struct {
			MemoryAccess map[string]string `json:"memoryAccess"`
		}
		if json.Unmarshal([]byte(config), &policy) != nil {
			writeErr(c, 409, "invalid environment policy")
			return
		}
		if (a.Operation == "put" || a.Operation == "delete") && policy.MemoryAccess[a.StoreID] == "read_only" {
			writeErr(c, 403, "memory store is mounted read_only")
			return
		}
		value, failure, err := applyDurableMemory(ctx, tx, a)
		if err != nil {
			fail(err)
			return
		}
		result = gin.H{"state": "SUCCEEDED", "result": value}
		if failure != "" {
			result = gin.H{"state": "FAILED", "error": failure}
		}
	}
	raw := mustJSON(result)
	if _, err = tx.Exec(ctx, `INSERT INTO durable_memory_receipts(owner_id,session_key,execution_id,request_hash,result_json) VALUES($1,$2,$3,$4,$5)`, owner, call.Session, call.ExecutionID, digest, raw); err != nil {
		fail(err)
		return
	}
	if err = tx.Commit(ctx); err != nil {
		fail(err)
		return
	}
	c.Data(200, "application/json", []byte(raw))
}

func applyDurableMemory(ctx context.Context, tx pgx.Tx, a durableMemoryArgs) (any, string, error) {
	if strings.HasPrefix(a.StoreID, "ms_personal_") && a.Path == personalProfilePath && (a.Operation == "put" || a.Operation == "delete") {
		return nil, "Only the user can edit pinned preferences", nil
	}
	if a.Operation == "search" {
		rows, err := tx.Query(ctx, `SELECT path,head_version FROM memories WHERE store_id=$1 AND path>$2 ORDER BY path LIMIT 101`, a.StoreID, a.After)
		if err != nil {
			return nil, "", err
		}
		defer rows.Close()
		items := []gin.H{}
		for rows.Next() {
			var path string
			var version int
			if err := rows.Scan(&path, &version); err != nil {
				return nil, "", err
			}
			items = append(items, gin.H{"path": path, "version": version})
		}
		var next any
		if len(items) > 100 {
			items = items[:100]
			next = items[99]["path"]
		}
		return gin.H{"items": items, "next": next}, "", rows.Err()
	}
	// Use the same document lock as the public Memory API.
	if _, err := tx.Exec(ctx, `SELECT pg_advisory_xact_lock(hashtextextended($1,0))`, a.StoreID+"/"+a.Path); err != nil {
		return nil, "", err
	}
	var id, content string
	var version int
	err := tx.QueryRow(ctx, `SELECT memory_id,content,head_version FROM memories WHERE store_id=$1 AND path=$2`, a.StoreID, a.Path).Scan(&id, &content, &version)
	if err != nil && !errors.Is(err, pgx.ErrNoRows) {
		return nil, "", err
	}
	if a.Operation == "get" {
		return gin.H{"path": a.Path, "content": content, "version": version, "found": version > 0}, "", nil
	}
	if version != *a.ExpectedVersion {
		return nil, "Memory version changed; read the current document before writing", nil
	}
	if a.Operation == "delete" {
		if version > 0 {
			if _, err = tx.Exec(ctx, `DELETE FROM memory_versions WHERE memory_id=$1`, id); err != nil {
				return nil, "", err
			}
			if _, err = tx.Exec(ctx, `DELETE FROM memories WHERE memory_id=$1`, id); err != nil {
				return nil, "", err
			}
		}
		return gin.H{"deleted": true, "path": a.Path}, "", nil
	}
	now := nowMillis()
	if version == 0 {
		id = shortID("mem_")
		_, err = tx.Exec(ctx, `INSERT INTO memories(memory_id,store_id,path,content,head_version,created_at,updated_at) VALUES($1,$2,$3,$4,1,$5,$5)`, id, a.StoreID, a.Path, a.Content, now)
	} else {
		_, err = tx.Exec(ctx, `UPDATE memories SET content=$1,head_version=$2,updated_at=$3 WHERE memory_id=$4`, a.Content, version+1, now, id)
	}
	if err != nil {
		return nil, "", err
	}
	_, err = tx.Exec(ctx, `INSERT INTO memory_versions(memory_id,version,content,created_at) VALUES($1,$2,$3,$4)`, id, version+1, a.Content, now)
	return gin.H{"path": a.Path, "version": version + 1}, "", err
}
