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

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/** Transaction staging and expiring leases for local checkpoint backends. */
public abstract class LocalCheckpointDatabase implements CheckpointKeyValueDatabase {

	@Override
	public final long nowMillis() {
		return System.currentTimeMillis();
	}

	@Override
	public final <T> T transaction(Function<Txn, T> action) {
		return transact(action::apply);
	}

	abstract <T> T transact(Function<Draft, T> action);

	@Override
	public final void claimSnapshot(Txn tx, String key, byte[] token, Duration ttl) {
		if (!((Draft) tx).claim(key, token, ttl)) {
			throw new IllegalStateException("Cannot allocate checkpoint body lease");
		}
	}

	@Override
	public final boolean claimLease(String key, byte[] token, Duration ttl) {
		return transact(tx -> tx.claim(key, token, ttl));
	}

	@Override
	public final boolean renewLease(String key, byte[] token, Duration ttl) {
		return transact(tx -> {
			if (!Arrays.equals(tx.get(key), token)) {
				return false;
			}
			tx.putLease(key, token, ttl);
			return true;
		});
	}

	@Override
	public final void releaseLease(String key, byte[] token) {
		transact(tx -> {
			if (Arrays.equals(tx.get(key), token)) {
				tx.remove(key);
			}
			return null;
		});
	}

	record Value(byte[] bytes, long expiresAt) {
	}

	abstract class Draft implements Txn {

		final Map<String, Value> changes = new LinkedHashMap<>();

		abstract byte[] stored(String key);

		abstract long storedLength(String key);

		@Override
		public final byte[] get(String key) {
			if (changes.containsKey(key)) {
				var value = changes.get(key);
				return value == null || expired(value.expiresAt()) ? null : value.bytes();
			}
			return stored(key);
		}

		@Override
		public final long length(String key) {
			if (changes.containsKey(key)) {
				var value = get(key);
				return value == null ? 0 : value.length;
			}
			return storedLength(key);
		}

		@Override
		public final void put(String key, byte[] value) {
			if (value.length == 0) {
				throw new IllegalArgumentException("Checkpoint keys require nonempty binary values");
			}
			changes.put(key, new Value(value, 0));
		}

		@Override
		public final void remove(String key) {
			changes.put(key, null);
		}

		private boolean claim(String key, byte[] token, Duration ttl) {
			if (get(key) != null) {
				return false;
			}
			putLease(key, token, ttl);
			return true;
		}

		private void putLease(String key, byte[] token, Duration ttl) {
			changes.put(key, new Value(token, Math.addExact(nowMillis(), ttl.toMillis())));
		}

	}

	final boolean expired(long expiresAt) {
		return expiresAt != 0 && expiresAt <= nowMillis();
	}

}
