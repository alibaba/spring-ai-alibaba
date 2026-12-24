/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph;

import com.alibaba.cloud.ai.graph.streaming.RunEventContext;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class RunnableConfigTest {

	@Test
	void reusingBuilderKeepsRunContextsIndependent() {
		var builder = RunnableConfig.builder();
		var first = builder.threadId("A").build();
		var second = builder.threadId("B").build();

		first.context().put("tag", "only-A");
		assertThat(second.context()).doesNotContainKey("tag");
		second.clearContext();
		assertThat(first.context()).containsEntry("tag", "only-A");
	}

	@Test
	void clearingCopyBuilderOnlyAffectsFutureBuilds() {
		var source = RunnableConfig.builder().build();
		source.context().put("tag", "seed");
		var builder = RunnableConfig.builder(source);
		var first = builder.build();

		builder.clearContext();
		assertThat(first.context()).containsEntry("tag", "seed");
		assertThat(builder.build().context()).isEmpty();
	}

	@Test
	void eventScopeSharesTheActionContext() {
		var config = RunnableConfig.builder().build();
		var scoped = config.withEventContext(mock(RunEventContext.class));

		scoped.context().put("tag", "shared");
		assertThat(config.context()).containsEntry("tag", "shared");
	}

}
