/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package store

import (
	"context"
	model "github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/controlplane/model"
	"github.com/google/uuid"
)

type ApplicationRepository interface {
	Create(context.Context, *model.Application) (*model.Application, error)
	Get(context.Context, uuid.UUID) (*model.Application, error)
	List(context.Context, string, string) ([]*model.Application, error)
	Update(context.Context, *model.Application, int64) (*model.Application, error)
	RecordRuntimeTokens(context.Context, uuid.UUID, int64) error
}
