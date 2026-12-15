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
package io.ma.managed.server.agentservice.platform;

import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.SessionBackend;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeHarness;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;

abstract class ManagedUserApiTestBase {
    private final List<DurableRuntime> runtimes = new ArrayList<>();

    protected DurableRuntime userRuntime(SessionBackend backend, ManagedProfileStore profiles) {
        var runtime = AgentScopeHarness.builder(backend, profiles, LiveEvents.local()).build();
        runtimes.add(runtime);
        return runtime;
    }

    @AfterEach
    void closeUserRuntimes() {
        runtimes.forEach(DurableRuntime::close);
    }
}
