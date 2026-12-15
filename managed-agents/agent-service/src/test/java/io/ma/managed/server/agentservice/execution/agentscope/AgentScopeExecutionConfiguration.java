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
package io.ma.managed.server.agentservice.execution.agentscope;

import io.agentscope.durable.DurableRuntime;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;

/** Only used to check the lifecycle of the SDK test fixture. */
final class AgentScopeExecutionConfiguration {
    // Platform tools can themselves submit child Turns. Dispatch only after both sides are wired.
    SmartInitializingSingleton startExecution(DurableRuntime runtime) {
        return runtime::start;
    }

    // The AgentScope JVM hook can interrupt inference while WebFlux is still draining SSE.
    // Fence active invocations before that interruption can be committed as a failed Turn.
    ApplicationListener<ContextClosedEvent> stopExecution(
            ApplicationContext owner, DurableRuntime runtime) {
        return event -> {
            if (event.getApplicationContext() == owner) runtime.close();
        };
    }
}
