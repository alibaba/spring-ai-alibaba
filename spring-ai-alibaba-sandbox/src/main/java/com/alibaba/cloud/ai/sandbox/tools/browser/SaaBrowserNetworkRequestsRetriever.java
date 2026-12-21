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

public class SaaBrowserNetworkRequestsRetriever extends BaseSandboxAwareTool<SaaBrowserNetworkRequestsRetriever.NetworkRequestsToolRequest, SaaBrowserNetworkRequestsRetriever.NetworkRequestsToolResponse> {
    public SaaBrowserNetworkRequestsRetriever() {
        super(SandboxToolDefinitions.BROWSER_NETWORK_REQUESTS);
    }

    @Override
    public NetworkRequestsToolResponse apply(NetworkRequestsToolRequest request, ToolContext toolContext) {
        String result = call(arguments());
        return new NetworkRequestsToolResponse(new Response(result, "Browser network requests completed"));
    }

    public record NetworkRequestsToolRequest() {
        public NetworkRequestsToolRequest() {
        }
    }

    public record NetworkRequestsToolResponse(@JsonProperty("Response") Response output) {
        public NetworkRequestsToolResponse(Response output) {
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
        return buildTool(NetworkRequestsToolRequest.class);
    }
}
