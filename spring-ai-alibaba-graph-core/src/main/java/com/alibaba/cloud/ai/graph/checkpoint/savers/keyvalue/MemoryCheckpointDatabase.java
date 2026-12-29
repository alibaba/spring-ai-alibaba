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
package com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** Process-local checkpoint database for tests. */
public final class MemoryCheckpointDatabase extends LocalCheckpointDatabase {

	private final Map<String, Value> values = new HashMap<>();

	private final Set<String> expiringKeys = new LinkedHashSet<>();

	@Override
	public String label() {
		return "memory";
	}

	@Override
	public Object transactionScope() {
		return this;
	}

	@Override
	public synchronized Iterable<String> scan(String prefix) {
		return values.keySet().stream().filter(key -> key.startsWith(prefix)).toList();
	}

	@Override
	synchronized <T> T transact(Function<Draft, T> action) {
		var draft = new Draft() {
			@Override
			byte[] stored(String key) {
				var value = values.get(key);
				return value == null || expired(value.expiresAt()) ? null : value.bytes();
			}

			@Override
			long storedLength(String key) {
				byte[] value = stored(key);
				return value == null ? 0 : value.length;
			}
		};
		T result = action.apply(draft);
		if (!draft.changes.isEmpty()) {
			expiringKeys.removeIf(key -> {
				if (!expired(values.get(key).expiresAt())) {
					return false;
				}
				values.remove(key);
				return true;
			});
			draft.changes.forEach((key, value) -> {
				if (value == null) {
					values.remove(key);
					expiringKeys.remove(key);
				}
				else {
					values.put(key, value);
					if (value.expiresAt() == 0) {
						expiringKeys.remove(key);
					}
					else {
						expiringKeys.add(key);
					}
				}
			});
		}
		return result;
	}

}
