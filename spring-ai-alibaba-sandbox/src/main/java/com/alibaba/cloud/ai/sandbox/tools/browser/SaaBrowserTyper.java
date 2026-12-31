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
import org.springframework.ai.chat.model.ToolContext;

public class SaaBrowserTyper extends BaseSandboxAwareTool<SaaBrowserTyper.TypeToolRequest, SaaBrowserTyper.TypeToolResponse> {
    public SaaBrowserTyper() {
        super(SandboxToolDefinitions.BROWSER_TYPE);
    }

    @Override
    public TypeToolResponse apply(TypeToolRequest request, ToolContext toolContext) {
        String result = call(arguments("element", request.element, "ref", request.ref, "text", request.text, "submit", request.submit, "slowly", request.slowly));
        return new TypeToolResponse(new Response(result, "Browser type completed"));
    }

    public record TypeToolRequest(
            @JsonProperty(required = true, value = "element") String element,
            @JsonProperty(required = true, value = "ref") String ref,
            @JsonProperty(required = true, value = "text") String text,
            @JsonProperty("submit") Boolean submit,
            @JsonProperty("slowly") Boolean slowly
    ) {
        public TypeToolRequest {
            if (submit == null) {
                submit = false;
            }
            if (slowly == null) {
                slowly = false;
            }
        }
    }

    public record TypeToolResponse(@JsonProperty("Response") Response output) {
        public TypeToolResponse(Response output) {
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
        return buildTool(TypeToolRequest.class);
    }
}
