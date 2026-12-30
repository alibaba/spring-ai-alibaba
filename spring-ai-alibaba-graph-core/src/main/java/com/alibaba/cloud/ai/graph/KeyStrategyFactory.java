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
package com.alibaba.cloud.ai.graph;

import java.util.List;
import java.util.Map;

/**
 * Factory interface for providing key strategy implementations. This interface is
 * designed to allow flexible creation of different KeyStrategy instances, which are used
 * for generating cache keys based on input parameters and system state. The apply method
 * should return a map of strategies keyed by String identifiers, enabling retrieval of
 * specific strategies by name when needed.
 *
 * @author disaster
 * @since 1.0.0.1
 */
@FunctionalInterface
public interface KeyStrategyFactory {

	/**
	 * Creates and returns a map of KeyStrategy instances. Implementations of this method
	 * should provide one or more named KeyStrategy implementations.
	 * @return a Map containing strategy names as keys and corresponding KeyStrategy
	 * instances as values
	 */
	Map<String, KeyStrategy> apply();

	/**
	 * Creates and returns the rules that apply to the state keys that are not
	 * registered one by one.
	 * <p>
	 * The map returned by {@link #apply()} holds one entry per state key, so a key is
	 * resolved with a plain map lookup. A rule applies a strategy to every state key
	 * that matches a predicate, which is what a registration through a pattern, a
	 * predicate, a suffix, a prefix or a substring needs, because those keys cannot be
	 * enumerated in advance.
	 * </p>
	 * <p>
	 * The default implementation registers no rule, so a factory that only knows exact
	 * keys keeps working as before. The interface stays functional, so an existing
	 * factory that is written as a lambda keeps compiling.
	 * </p>
	 * @return the rules of this factory, never null
	 */
	default List<KeyStrategyRule> rules() {
		return KeyStrategyRule.NONE;
	}

}
