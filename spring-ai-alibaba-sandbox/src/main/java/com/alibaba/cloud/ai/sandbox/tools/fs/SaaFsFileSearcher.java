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

package com.alibaba.cloud.ai.sandbox.tools.fs;

import com.alibaba.cloud.ai.sandbox.BaseSandboxAwareTool;
import com.alibaba.cloud.ai.sandbox.spi.SandboxToolDefinitions;
import com.alibaba.cloud.ai.sandbox.RuntimeFunctionToolCallback;
import com.fasterxml.jackson.annotation.JsonClassDescription;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import org.springframework.ai.chat.model.ToolContext;

public class SaaFsFileSearcher extends BaseSandboxAwareTool<SaaFsFileSearcher.SearchFilesToolRequest, SaaFsFileSearcher.SearchFilesToolResponse> {
    public SaaFsFileSearcher() {
        super(SandboxToolDefinitions.FS_SEARCH_FILES);
    }

    @Override
    public SearchFilesToolResponse apply(SearchFilesToolRequest request, ToolContext toolContext) {
        String[] excludePatterns = request.excludePatterns == null ? new String[0] : request.excludePatterns;
        String result = call(arguments("path", request.path, "pattern", request.pattern, "excludePatterns", (Object) excludePatterns));
        return new SearchFilesToolResponse(new Response(result, "Filesystem search_files completed"));
    }

    public record SearchFilesToolRequest(
            @JsonProperty(required = true, value = "path")
            @JsonPropertyDescription("Starting path for the search")
            String path,
            @JsonProperty(required = true, value = "pattern")
            @JsonPropertyDescription("Pattern to match files/directories")
            String pattern,
            @JsonProperty(value = "excludePatterns")
            @JsonPropertyDescription("Patterns to exclude from search")
            String[] excludePatterns
    ) {
        public SearchFilesToolRequest(String path, String pattern, String[] excludePatterns) {
            this.path = path;
            this.pattern = pattern;
            this.excludePatterns = excludePatterns;
        }
    }

    public record SearchFilesToolResponse(@JsonProperty("Response") Response output) {
        public SearchFilesToolResponse(Response output) {
            this.output = output;
        }
    }

    @JsonClassDescription("The result contains filesystem tool output and execution message")
    public record Response(String result, String message) {
        public Response(String result, String message) {
            this.result = result;
            this.message = message;
        }

        @JsonProperty(required = true, value = "result")
        @JsonPropertyDescription("tool output")
        public String result() {
            return this.result;
        }

        @JsonProperty(required = true, value = "message")
        @JsonPropertyDescription("execute result")
        public String message() {
            return this.message;
        }
    }

    public RuntimeFunctionToolCallback<?, ?> buildTool() {
        return buildTool(SearchFilesToolRequest.class);
    }
}
