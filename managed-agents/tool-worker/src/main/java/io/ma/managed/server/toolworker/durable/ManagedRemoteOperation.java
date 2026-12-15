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
package io.ma.managed.server.toolworker.durable;

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.Executor;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import java.util.Map;

/** Durable owns dispatch and recovery. Only the role-authenticated platform endpoint can resolve the target. */
final class ManagedRemoteOperation implements Executor {
    private final ManagedRuntimeClient platform;

    private final String operation;

    ManagedRemoteOperation(ManagedRuntimeClient platform, String operation) {
        this.operation = operation;
        this.platform = platform;
    }

    public Capabilities capabilities() {
        return new Capabilities(true, true, true);
    }

    public ExecutionResult startExecution(ExecutionRequest request) {
        return call("start", request);
    }

    public ExecutionResult query(ExecutionRequest request, String handle) {
        return call("query", request);
    }

    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        return call("cancel", request);
    }

    private ExecutionResult call(String action, ExecutionRequest request) {
        return DurableJson.convert(
                platform.call(
                        operation,
                        Map.of("session", request.session(), "action", action, "request", request)),
                ExecutionResult.class);
    }
}
