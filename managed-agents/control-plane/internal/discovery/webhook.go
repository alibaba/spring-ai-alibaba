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

package discovery

import (
	"context"
	"fmt"
	"net/http"

	"sigs.k8s.io/controller-runtime/pkg/webhook/admission"

	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/api/v1alpha1"
	"github.com/alibaba/spring-ai-alibaba/managed-agents/control-plane/v2/internal/adapter"
)

// +kubebuilder:webhook:path=/validate-managed-ma-internal-v1alpha1-agent,mutating=false,failurePolicy=fail,sideEffects=None,groups=managed.ma.internal,resources=agents,verbs=create;update,versions=v1alpha1,name=vagent.managed.ma.internal,admissionReviewVersions=v1

// AgentValidator implements a ValidatingWebhook for Agent CRD admission.
type AgentValidator struct {
	decoder admission.Decoder
}

// NewAgentValidator creates the webhook handler.
func NewAgentValidator(decoder admission.Decoder) *AgentValidator {
	return &AgentValidator{decoder: decoder}
}

// Handle validates Agent CRD create/update requests.
func (v *AgentValidator) Handle(ctx context.Context, req admission.Request) admission.Response {
	agent := &v1alpha1.Agent{}
	if err := v.decoder.Decode(req, agent); err != nil {
		return admission.Errored(http.StatusBadRequest, err)
	}

	if err := v.validate(agent); err != nil {
		return admission.Denied(err.Error())
	}

	return admission.Allowed("")
}

func (v *AgentValidator) validate(agent *v1alpha1.Agent) error {
	// Type-specific mutual exclusivity validation
	switch agent.Spec.Type {
	case v1alpha1.AgentTypeDeclarative:
		if agent.Spec.Declarative == nil {
			return fmt.Errorf("spec.declarative is required when type=Declarative")
		}
		if agent.Spec.BYO != nil {
			return fmt.Errorf("spec.byo must be empty when type=Declarative")
		}
		// Declarative agents are built by an adapter, so the runtime must be registered.
		if !adapter.IsRegistered(agent.Spec.Runtime) {
			return fmt.Errorf("unsupported runtime %q: no data plane adapter registered", agent.Spec.Runtime)
		}

	case v1alpha1.AgentTypeBYO:
		if agent.Spec.BYO == nil {
			return fmt.Errorf("spec.byo is required when type=BYO")
		}
		if agent.Spec.Declarative != nil {
			return fmt.Errorf("spec.declarative must be empty when type=BYO")
		}

		// BYO: image and workloadRef are mutually exclusive
		hasImage := agent.Spec.BYO.Image != ""
		hasWorkloadRef := agent.Spec.BYO.WorkloadRef != nil
		if !hasImage && !hasWorkloadRef {
			return fmt.Errorf("spec.byo must specify either image or workloadRef")
		}
		if hasImage && hasWorkloadRef {
			return fmt.Errorf("spec.byo.image and spec.byo.workloadRef are mutually exclusive")
		}

		// workloadRef mode: replicas and resources don't apply
		if hasWorkloadRef {
			if agent.Spec.BYO.Replicas != nil {
				return fmt.Errorf("spec.byo.replicas is not applicable in workloadRef mode")
			}
		}
		// image mode: the control plane builds the Deployment via an adapter.
		if hasImage && !adapter.IsRegistered(agent.Spec.Runtime) {
			return fmt.Errorf("unsupported runtime %q: no data plane adapter registered", agent.Spec.Runtime)
		}

	default:
		return fmt.Errorf("spec.type must be Declarative or BYO, got %q", agent.Spec.Type)
	}

	return nil
}
