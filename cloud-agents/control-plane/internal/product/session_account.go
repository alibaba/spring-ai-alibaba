// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.

package product

import (
	"errors"
	"strings"

	"github.com/gin-gonic/gin"
	"github.com/jackc/pgx/v5"
)

// Private directory for Agent Service. Do not expose the account catalog to participants.
func (s *Server) sessionAccount(c *gin.Context) {
	var in struct{ Username, UserID string }
	if c.ShouldBindJSON(&in) != nil || (in.Username == "") == (in.UserID == "") {
		writeErr(c, 400, "Specify one account")
		return
	}
	ctx := c.Request.Context()
	if bearer := c.GetHeader("Authorization"); bearer != "" {
		claims, err := s.VerifyAccountToken(ctx, strings.TrimPrefix(bearer, "Bearer "))
		if err != nil || claims.Subject != in.UserID {
			writeErr(c, 403, "Invalid login")
			return
		}
	}
	var user, name string
	var version int64
	err := s.db.Pool.QueryRow(ctx, `SELECT user_id,username,auth_version FROM users WHERE NOT disabled AND (($1<>'' AND user_id=$1) OR ($2<>'' AND username=$2))`, in.UserID, in.Username).Scan(&user, &name, &version)
	if err != nil {
		if !errors.Is(err, pgx.ErrNoRows) {
			writeErr(c, 503, "Directory unavailable")
			return
		}
		writeErr(c, 403, "Account unavailable")
		return
	}
	c.JSON(200, gin.H{"user": user, "username": name, "version": version})
}
