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
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryCheckpointDatabaseTest {

	private static final byte[] TOKEN = { 1 };

	private static final byte[] VALUE = { 2 };

	private static final Duration TTL = Duration.ofHours(1);

	private final MemoryCheckpointDatabase database = new MemoryCheckpointDatabase();

	@Test
	void expiresLeasesOnlyOnSuccessfulMutatingCommits() {
		assertTrue(database.claimLease("live", TOKEN, TTL));
		assertTrue(database.claimLease("expired", TOKEN, Duration.ZERO));

		assertNull(database.transaction(tx -> tx.get("expired")));
		assertTrue(containsKey("expired"));
		assertThrows(IllegalStateException.class, () -> database.transaction(tx -> {
			tx.put("rolledBack", VALUE);
			throw new IllegalStateException("roll back");
		}));
		assertTrue(containsKey("expired"));
		assertFalse(containsKey("rolledBack"));

		put("unrelated");
		assertFalse(containsKey("expired"));
		assertArrayEquals(TOKEN, database.transaction(tx -> tx.get("live")));
		assertArrayEquals(VALUE, database.transaction(tx -> tx.get("unrelated")));
	}

	@Test
	void renewsAndReclaimsLeasesWithoutKeepingStaleDeadlines() {
		assertTrue(database.claimLease("lease", TOKEN, TTL));
		assertFalse(database.renewLease("lease", VALUE, Duration.ZERO));
		assertTrue(database.renewLease("lease", TOKEN, Duration.ZERO));
		assertNull(database.transaction(tx -> tx.get("lease")));
		assertTrue(database.claimLease("lease", VALUE, TTL));

		put("unrelated");
		assertArrayEquals(VALUE, database.transaction(tx -> tx.get("lease")));
		database.releaseLease("lease", VALUE);
		put("unrelated");
		assertFalse(containsKey("lease"));
	}

	@Test
	void keepsPermanentOverwriteDuringLeaseCleanup() {
		assertTrue(database.claimLease("lease", TOKEN, TTL));
		put("lease");

		assertFalse(database.renewLease("lease", TOKEN, Duration.ZERO));
		put("unrelated");
		assertArrayEquals(VALUE, database.transaction(tx -> tx.get("lease")));
	}

	private boolean containsKey(String key) {
		return StreamSupport.stream(database.scan(key).spliterator(), false).anyMatch(key::equals);
	}

	private void put(String key) {
		database.transaction(tx -> {
			tx.put(key, VALUE);
			return null;
		});
	}

}
