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
package com.alibaba.cloud.ai.graph.async.internal;

import java.util.ArrayDeque;
import java.util.List;

import com.alibaba.cloud.ai.graph.async.AsyncGenerator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SuppressWarnings("deprecation")
class UnmodifiableDequeTest {

	@Test
	void iteratorsCannotDiscardTheGeneratorResult() {
		var completed = AsyncGenerator.Data.<String>done("finished");
		var generator = new AsyncGenerator.WithEmbed<String>(() -> completed);
		var results = generator.resultValues();
		generator.next();

		var forward = results.iterator();
		assertSame(completed, forward.next());
		assertThrows(UnsupportedOperationException.class, forward::remove);

		var reverse = results.descendingIterator();
		assertSame(completed, reverse.next());
		assertThrows(UnsupportedOperationException.class, reverse::remove);
		assertEquals("finished", generator.resultValue().orElseThrow());
	}

	@Test
	void removeIfCannotDeleteMatchingElementsFromTheLiveView() {
		var source = new ArrayDeque<Integer>();
		var view = new UnmodifiableDeque<>(source);
		assertFalse(view.removeIf(value -> true));

		source.addAll(List.of(1, 2));
		assertFalse(view.removeIf(value -> value > 2));
		assertThrows(UnsupportedOperationException.class, () -> view.removeIf(value -> value == 2));
		assertEquals(List.of(1, 2), List.copyOf(source));
	}

}
