/*
 * Copyright 2024-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.checkpoint.config;

import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SaverConfigBuilderTest {

	@Test
	void registeringAnotherSaverDoesNotChangeTheEarlierBuild() {
		MemorySaver first = MemorySaver.builder().build();
		SaverConfig.Builder builder = SaverConfig.builder().register(first);
		SaverConfig built = builder.build();

		builder.register(MemorySaver.builder().build());

		assertNotSame(built, builder.build());
		assertEquals(1, built.getAll().size());
		assertSame(first, built.get());
	}

	@Test
	void changingTheCacheFlagDoesNotChangeTheEarlierBuild() {
		SaverConfig.Builder builder = SaverConfig.builder().register(MemorySaver.builder().build());
		SaverConfig built = builder.build();

		builder.latestCheckpointCacheEnabled(true);

		assertFalse(built.latestCheckpointCacheEnabled());
		assertTrue(builder.build().latestCheckpointCacheEnabled());
	}

	@Test
	void buildKeepsTheRegisteredSaversAndCacheFlag() {
		MemorySaver first = MemorySaver.builder().build();
		MemorySaver second = MemorySaver.builder().build();
		SaverConfig built = SaverConfig.builder()
			.register(first)
			.register(second)
			.latestCheckpointCacheEnabled(true)
			.build();

		assertEquals(2, built.getAll().size());
		assertSame(first, built.getAll().get(0));
		assertSame(second, built.getAll().get(1));
		assertTrue(built.latestCheckpointCacheEnabled());
	}

}
