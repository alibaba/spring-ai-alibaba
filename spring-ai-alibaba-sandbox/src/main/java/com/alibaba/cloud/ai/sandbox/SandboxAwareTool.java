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

package com.alibaba.cloud.ai.sandbox;

import com.alibaba.cloud.ai.sandbox.spi.SandboxSession;
import com.alibaba.cloud.ai.sandbox.spi.SandboxToolSchema;
import org.springframework.ai.chat.model.ToolContext;

import java.util.function.BiFunction;

/**
 * A Spring AI tool function bound to a sandbox session.
 *
 * <p>Implementations talk to the sandbox only through {@link SandboxSession}, so the
 * callback class path does not depend on any concrete sandbox backend.
 */
public interface SandboxAwareTool<Req, Res> extends BiFunction<Req, ToolContext, Res> {

	SandboxSession getSession();

	void setSession(SandboxSession session);

	SandboxToolSchema getSchema();

}
