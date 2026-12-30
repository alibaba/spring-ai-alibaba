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

import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.util.List;
import java.util.Map;

/**
 * Resolves the {@link KeyStrategy} that applies to a state key.
 * <p>
 * This is the single place where the precedence between an exactly registered key and a
 * rule is decided. Every lookup of a strategy goes through it, so that the rules of a
 * graph behave the same everywhere.
 * </p>
 */
public final class KeyStrategyResolver {

	// A distinct instance survives shallow strategy-map copies in clones and snapshots.
	// Unlike an explicitly registered REPLACE, it only makes the key eligible for resume.
	static final KeyStrategy UNTRACKED_FALLBACK = new ReplaceStrategy();

	private KeyStrategyResolver() {
	}

	/**
	 * Resolves the strategy that applies to the given state key.
	 * <p>
	 * A key that is registered exactly wins over a rule that matches it. The reason is
	 * that an exact registration names one key, while a rule names a shape of keys, so
	 * the exact registration is the more specific of the two and the one the caller
	 * wrote for that key.
	 * </p>
	 * <p>
	 * Among the rules that match, the one that was added last wins. The reason is that
	 * a later registration is the more recent statement of intent, so it is able to
	 * override an earlier one.
	 * </p>
	 * @param strategies the strategies registered for the exact state keys, may be null
	 * @param rules the rules that apply to the matching state keys, may be null
	 * @param key the state key to resolve
	 * @return the strategy that applies to the key, or null when none applies
	 */
	public static KeyStrategy resolve(Map<String, KeyStrategy> strategies, List<KeyStrategyRule> rules, String key) {
		var exact = strategies == null ? null : strategies.get(key);
		if (exact != null && exact != UNTRACKED_FALLBACK) {
			return exact;
		}
		// Observation listeners rely on the execution ID being a scalar. A broad
		// application rule must not reduce this engine-generated value.
		if (rules != null && !GraphLifecycleListener.EXECUTION_ID_KEY.equals(key)) {
			for (var i = rules.size() - 1; i >= 0; i--) {
				var rule = rules.get(i);
				if (rule.matches(key)) {
					return rule.strategy();
				}
			}
		}
		return exact;
	}

	/**
	 * Checks whether a strategy applies to the given state key, either because the key
	 * is registered exactly or because a rule matches it.
	 * @param strategies the strategies registered for the exact state keys, may be null
	 * @param rules the rules that apply to the matching state keys, may be null
	 * @param key the state key to check
	 * @return true when a strategy applies to the key
	 */
	public static boolean contains(Map<String, KeyStrategy> strategies, List<KeyStrategyRule> rules, String key) {
		return resolve(strategies, rules, key) != null;
	}

}
