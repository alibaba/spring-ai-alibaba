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

package httpapi

import (
	"net/http"

	"github.com/gin-gonic/gin"
	"k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"sigs.k8s.io/controller-runtime/pkg/client"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/api/v1alpha1"
)

func (s *Server) createModelConfig(c *gin.Context) {
	namespace := c.DefaultQuery("namespace", defaultNamespace)

	var spec v1alpha1.ModelConfigSpec
	if err := c.ShouldBindJSON(&spec); err != nil {
		c.JSON(http.StatusBadRequest, ErrorResponse{Error: err.Error()})
		return
	}

	name := c.Query("name")
	if name == "" {
		c.JSON(http.StatusBadRequest, ErrorResponse{Error: "name query parameter required"})
		return
	}

	mc := &v1alpha1.ModelConfig{
		ObjectMeta: metav1.ObjectMeta{
			Name:      name,
			Namespace: namespace,
		},
		Spec: spec,
	}

	if err := s.client.Create(c.Request.Context(), mc); err != nil {
		if errors.IsAlreadyExists(err) {
			c.JSON(http.StatusConflict, ErrorResponse{Error: "modelconfig already exists"})
			return
		}
		c.JSON(http.StatusInternalServerError, ErrorResponse{Error: err.Error()})
		return
	}

	c.JSON(http.StatusCreated, mc)
}

func (s *Server) listModelConfigs(c *gin.Context) {
	namespace := c.DefaultQuery("namespace", "")
	limit := parseLimit(c, 100)
	continueToken := c.Query("continue")

	var list v1alpha1.ModelConfigList
	opts := []client.ListOption{}
	if namespace != "" {
		opts = append(opts, client.InNamespace(namespace))
	}
	if limit > 0 {
		opts = append(opts, client.Limit(int64(limit)))
	}
	if continueToken != "" {
		opts = append(opts, client.Continue(continueToken))
	}
	if err := s.client.List(c.Request.Context(), &list, opts...); err != nil {
		c.JSON(http.StatusInternalServerError, ErrorResponse{Error: err.Error()})
		return
	}

	if a := accessFrom(c); a != nil {
		visible := make([]v1alpha1.ModelConfig, 0, len(list.Items))
		for _, item := range list.Items {
			if a.Namespace.Decide(a.User, "model:"+item.Name, "inspect").Allowed {
				visible = append(visible, item)
			}
		}
		list.Items = visible
	}
	resp := gin.H{"items": list.Items}
	if list.Continue != "" {
		resp["metadata"] = ListMetadata{Continue: list.Continue}
	}
	c.JSON(http.StatusOK, resp)
}

func (s *Server) getModelConfig(c *gin.Context) {
	name := c.Param("name")
	namespace := c.DefaultQuery("namespace", defaultNamespace)

	var mc v1alpha1.ModelConfig
	if err := s.client.Get(c.Request.Context(), types.NamespacedName{Name: name, Namespace: namespace}, &mc); err != nil {
		if errors.IsNotFound(err) {
			c.JSON(http.StatusNotFound, ErrorResponse{Error: "modelconfig not found"})
			return
		}
		c.JSON(http.StatusInternalServerError, ErrorResponse{Error: err.Error()})
		return
	}

	c.JSON(http.StatusOK, mc)
}

func (s *Server) patchModelConfig(c *gin.Context) {
	name := c.Param("name")
	namespace := c.DefaultQuery("namespace", defaultNamespace)

	var mc v1alpha1.ModelConfig
	if err := s.client.Get(c.Request.Context(), types.NamespacedName{Name: name, Namespace: namespace}, &mc); err != nil {
		if errors.IsNotFound(err) {
			c.JSON(http.StatusNotFound, ErrorResponse{Error: "modelconfig not found"})
			return
		}
		c.JSON(http.StatusInternalServerError, ErrorResponse{Error: err.Error()})
		return
	}

	var patch v1alpha1.ModelConfigSpec
	if err := c.ShouldBindJSON(&patch); err != nil {
		c.JSON(http.StatusBadRequest, ErrorResponse{Error: err.Error()})
		return
	}

	if patch.Provider != "" {
		mc.Spec.Provider = patch.Provider
	}
	if patch.Model != "" {
		mc.Spec.Model = patch.Model
	}
	if patch.Options != nil {
		mc.Spec.Options = patch.Options
	}

	if err := s.client.Update(c.Request.Context(), &mc); err != nil {
		c.JSON(http.StatusInternalServerError, ErrorResponse{Error: err.Error()})
		return
	}

	c.JSON(http.StatusOK, mc)
}

func (s *Server) deleteModelConfig(c *gin.Context) {
	name := c.Param("name")
	namespace := c.DefaultQuery("namespace", defaultNamespace)

	var mc v1alpha1.ModelConfig
	if err := s.client.Get(c.Request.Context(), types.NamespacedName{Name: name, Namespace: namespace}, &mc); err != nil {
		if errors.IsNotFound(err) {
			c.JSON(http.StatusNotFound, ErrorResponse{Error: "modelconfig not found"})
			return
		}
		c.JSON(http.StatusInternalServerError, ErrorResponse{Error: err.Error()})
		return
	}

	if err := s.client.Delete(c.Request.Context(), &mc); err != nil {
		c.JSON(http.StatusInternalServerError, ErrorResponse{Error: err.Error()})
		return
	}

	c.Status(http.StatusNoContent)
}
