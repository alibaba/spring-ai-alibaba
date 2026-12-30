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

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * A strategy rule that applies to the state keys matching a predicate.
 * <p>
 * A strategy map holds one entry per state key, so a key is resolved with a plain map
 * lookup. The keys that are registered through a pattern, a predicate, a suffix, a
 * prefix or a substring cannot be enumerated in advance, because the set of state keys
 * is only known once the graph runs. Those registrations are therefore kept as rules,
 * which are matched whenever a key is resolved.
 * </p>
 *
 * @param predicate decides which state keys the rule applies to
 * @param strategy the strategy to apply to the matching state keys
 */
public record KeyStrategyRule(Predicate<String> predicate, KeyStrategy strategy) {

	/**
	 * Checks whether the rule applies to the given state key.
	 * @param key the state key to check
	 * @return true when the rule applies to the key
	 */
	public boolean matches(String key) {
		return key != null && predicate.test(key);
	}

	/**
	 * An immutable list of rules that holds none.
	 */
	public static final List<KeyStrategyRule> NONE = List.of();

	/**
	 * Creates a mutable list of rules.
	 * @return a new empty list of rules
	 */
	public static List<KeyStrategyRule> mutableList() {
		return new ArrayList<>();
	}

}
