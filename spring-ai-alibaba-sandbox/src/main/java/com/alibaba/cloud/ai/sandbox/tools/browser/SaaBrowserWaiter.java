/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.alibaba.cloud.ai.sandbox.tools.browser;

import com.alibaba.cloud.ai.sandbox.BaseSandboxAwareTool;
import com.alibaba.cloud.ai.sandbox.spi.SandboxToolDefinitions;
import com.alibaba.cloud.ai.sandbox.RuntimeFunctionToolCallback;
import com.fasterxml.jackson.annotation.JsonClassDescription;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import org.springframework.ai.chat.model.ToolContext;

public class SaaBrowserWaiter extends BaseSandboxAwareTool<SaaBrowserWaiter.WaitForToolRequest, SaaBrowserWaiter.WaitForToolResponse> {
    public SaaBrowserWaiter() {
        super(SandboxToolDefinitions.BROWSER_WAIT_FOR);
    }

    @Override
    public WaitForToolResponse apply(WaitForToolRequest request, ToolContext toolContext) {
        String result = call(arguments("time", request.time, "text", request.text, "textGone", request.textGone));
        return new WaitForToolResponse(new Response(result, "Browser wait_for completed"));
    }

    public record WaitForToolRequest(
            @JsonProperty("time") @JsonPropertyDescription("time in seconds") Double time,
            @JsonProperty("text") String text,
            @JsonProperty("textGone") String textGone
    ) {
        public WaitForToolRequest {
            if (time == null) {
                time = 0.0;
            }
            if (text == null) {
                text = "";
            }
            if (textGone == null) {
                textGone = "";
            }
        }
    }

    public record WaitForToolResponse(@JsonProperty("Response") Response output) {
        public WaitForToolResponse(Response output) {
            this.output = output;
        }
    }

    @JsonClassDescription("The result contains browser tool output and message")
    public record Response(String result, String message) {
        public Response(String result, String message) {
            this.result = result;
            this.message = message;
        }

        @JsonProperty(required = true, value = "result")
        public String result() {
            return this.result;
        }

        @JsonProperty(required = true, value = "message")
        public String message() {
            return this.message;
        }
    }

    public RuntimeFunctionToolCallback<?, ?> buildTool() {
        return buildTool(WaitForToolRequest.class);
    }
}
