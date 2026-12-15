// Copyright 2024-2026 the original author or authors.
// Licensed under the Apache License, Version 2.0.
package httpapi

type durableEvent struct {
	SchemaVersion string `json:"schemaVersion"`
	EventID       string `json:"eventId"`
	Session       struct {
		Namespace string `json:"namespace"`
		SessionID string `json:"sessionId"`
	} `json:"session"`
	RunID    string         `json:"runId"`
	Sequence string         `json:"sequence"`
	Cursor   string         `json:"cursor"`
	Type     string         `json:"type"`
	Data     map[string]any `json:"data"`
}
type durableEventPage struct {
	Events        []durableEvent `json:"events"`
	Cursor        string         `json:"cursor"`
	HighWatermark string         `json:"highWatermark"`
}

func (p durableEventPage) more() bool {
	return len(p.Events) > 0 && p.Events[len(p.Events)-1].Sequence != p.HighWatermark
}

// Product Invocation progress is a projection. Durable remains the execution authority.
func durableProgress(event durableEvent) (string, map[string]any) {
	data := map[string]any{"turn_id": event.RunID, "run_id": event.RunID}
	for k, v := range event.Data {
		data[k] = v
	}
	switch event.Type {
	case "message.delta":
		data["item_id"] = data["messageId"]
		data["content"] = []any{map[string]any{"type": "text", "text": data["text"]}}
		return "item.delta", data
	case "message.completed":
		data["item_id"] = data["messageId"]
		data["item"] = data["message"]
		return "item.completed", data
	case "interaction.requested", "interaction.resolved":
		if data["automatic"] == true || data["kind"] != "confirmation" {
			return "", nil
		}
		data["request_id"] = data["id"]
		data["tool_call"] = data["call"]
		if event.Type == "interaction.requested" {
			return "required_action.created", data
		}
		return "required_action.resolved", data
	case "run.succeeded", "run.failed", "run.cancelled":
		status := map[string]string{"run.succeeded": "completed", "run.failed": "failed", "run.cancelled": "cancelled"}[event.Type]
		data["status"] = status
		return "execution.ended", data
	case "tool.requested":
		call, _ := data["call"].(map[string]any)
		data["tool_call_id"], data["name"], data["input"] = call["callId"], call["name"], call["arguments"]
		data["task_id"] = data["executionId"]
		return "tool.requested", data
	case "tool.result.accepted":
		data["task_id"] = data["executionId"]
		data["tool_call_id"] = data["callId"]
		result, _ := data["result"].(map[string]any)
		if result["state"] == "SUCCEEDED" {
			data["status"] = "completed"
		} else if result["state"] == "CANCELLED" {
			data["status"] = "cancelled"
		} else {
			data["status"] = "failed"
		}
		data["result"] = result["result"]
		data["error"] = result["error"]
		return "tool.completed", data
	case "tool.output", "tool.output.gap", "tool.progress":
		data["task_id"] = data["executionId"]
		data["tool_call_id"] = data["callId"]
		if event.Type == "tool.output.gap" {
			return "tool.output_gap", data
		}
		if event.Type == "tool.output" {
			return "tool.delta", data
		}
		return "tool.progress", data
	}
	return "", nil
}
