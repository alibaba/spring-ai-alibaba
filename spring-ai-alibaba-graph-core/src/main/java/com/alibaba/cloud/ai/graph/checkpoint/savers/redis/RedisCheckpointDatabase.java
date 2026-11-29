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
package com.alibaba.cloud.ai.graph.checkpoint.savers.redis;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.redisson.api.RBucket;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Optimistic transactions for checkpoint keys on one Redis primary. */
final class RedisCheckpointDatabase {

	static final String PREFIX = "graph:checkpoint:managed:";
	private static final Logger logger = LoggerFactory.getLogger(RedisCheckpointDatabase.class);
	private static final byte[] TOMBSTONE = new byte[0];
	private static final ObjectMapper JSON = new ObjectMapper();
	private static final int MAX_ATTEMPTS = 40;
	// Each MSET entry uses two slots in Lua's unpack result.
	private static final int MAX_WRITES = 3000;

	private static final String APPLY = """
			local checks = tonumber(ARGV[1])
			local arg = 2
			for i = 1, checks do
			    local kind = ARGV[arg]
			    local expected = ARGV[arg + 1]
			    if kind == 'length' then
			        if redis.call('STRLEN', KEYS[i]) ~= tonumber(expected) then return 0 end
			    else
			        local actual = redis.call('GET', KEYS[i])
			        if kind == 'missing' then
			            if actual then return 0 end
			        elseif actual ~= expected then return 0 end
			    end
			    arg = arg + 2
			end
			local writes = {}
			for i = checks + 1, #KEYS do
			    writes[#writes + 1] = KEYS[i]
			    writes[#writes + 1] = ARGV[arg]
			    arg = arg + 1
			end
			-- Redis scripts do not roll back after a command error. Publish with
			-- exactly one mutating command, after every dependency was checked.
			if #writes > 0 then redis.call('MSET', unpack(writes)) end
			return 1
			""";
	private static final String CLEAN = """
			for i = 1, #KEYS do
			    if redis.call('STRLEN', KEYS[i]) == 0 then redis.call('UNLINK', KEYS[i]) end
			end
			return 1
			""";
	private static final String EXTEND_LEASE = """
			if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
			return redis.call('PEXPIRE', KEYS[1], ARGV[2])
			""";
	private static final String RELEASE_LEASE = """
			if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
			return redis.call('DEL', KEYS[1])
			""";

	private final RedissonClient client;

	RedisCheckpointDatabase(RedissonClient client) {
		this.client = Objects.requireNonNull(client, "redisson");
	}

	void validatePrimary() {
		if (!client.getConfig().isSingleConfig()) {
			throw new IllegalArgumentException("Managed Redis checkpoints require Redisson single-server mode");
		}
		var info = text(script("""
				return redis.call('INFO', 'replication') .. redis.call('INFO', 'memory') .. redis.call('INFO', 'cluster')
				""", RScript.ReturnType.VALUE, List.of(PREFIX)));
		var fields = info.lines().toList();
		if (!fields.contains("role:master") || !fields.contains("cluster_enabled:0")) {
			throw new IllegalArgumentException("Managed Redis checkpoints require a standalone primary");
		}
		if (!fields.contains("maxmemory_policy:noeviction")) {
			throw new IllegalArgumentException("Managed Redis checkpoints require maxmemory-policy noeviction");
		}
	}

	boolean sharesTransactionWith(RedisCheckpointDatabase other) {
		return client == other.client;
	}

	<T> T transaction(Function<Txn, T> action) {
		for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
			var tx = new Txn();
			T result;
			try {
				result = action.apply(tx);
			}
			catch (RuntimeException failure) {
				// A failed validation may have observed an inconsistent draft.
				if (tx.apply(false)) {
					throw failure;
				}
				backoff();
				continue;
			}
			if (tx.apply(true)) {
				tx.cleanTombstones();
				return result;
			}
			backoff();
		}
		throw new IllegalStateException("Redis checkpoint changed concurrently; retry the operation");
	}

	private static void backoff() {
		if (Thread.currentThread().isInterrupted()) {
			throw new IllegalStateException("Interrupted while committing Redis checkpoint");
		}
		LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(250_000, 3_000_001));
	}

	Iterable<String> scan(String prefix) {
		return client.getKeys().getKeysByPattern(prefix + "*", 100);
	}

	long nowMillis() {
		return script("""
				local now = redis.call('TIME')
				return now[1] * 1000 + math.floor(now[2] / 1000)
				""", RScript.ReturnType.INTEGER, List.of(PREFIX));
	}

	boolean claimLease(String key, byte[] token, Duration ttl) {
		return bucket(key).setIfAbsent(token, ttl);
	}

	boolean renewLease(String key, byte[] token, Duration ttl) {
		return this.<Long>script(EXTEND_LEASE, RScript.ReturnType.INTEGER, List.of(key), token, decimal(ttl.toMillis())) == 1L;
	}

	void releaseLease(String key, byte[] token) {
		script(RELEASE_LEASE, RScript.ReturnType.INTEGER, List.of(key), token);
	}

	<T> T script(String source, RScript.ReturnType type, List<Object> keys, Object... args) {
		return client.getScript(ByteArrayCodec.INSTANCE).eval(RScript.Mode.READ_WRITE, source, type, keys, args);
	}

	private RBucket<byte[]> bucket(String key) {
		return client.getBucket(key, ByteArrayCodec.INSTANCE);
	}

	static String component(String value) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(value));
	}

	static byte[] bytes(String value) {
		return value.getBytes(UTF_8);
	}

	static String text(byte[] value) {
		return new String(value, UTF_8);
	}

	private static byte[] decimal(long value) {
		return bytes(Long.toString(value));
	}

	static byte[] json(Object value) {
		try {
			return JSON.writeValueAsBytes(value);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot encode Redis checkpoint metadata", ex);
		}
	}

	static <T> T decode(byte[] value, Class<T> type) {
		try {
			return JSON.readValue(value, type);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot read Redis checkpoint metadata", ex);
		}
	}

	final class Txn {

		private final Map<String, byte[]> values = new LinkedHashMap<>();
		private final Map<String, Long> lengths = new LinkedHashMap<>();
		private final Map<String, byte[]> writes = new LinkedHashMap<>();

		byte[] get(String key) {
			if (writes.containsKey(key)) {
				return live(writes.get(key));
			}
			if (!values.containsKey(key)) {
				values.put(key, bucket(key).get());
			}
			return live(values.get(key));
		}

		<T> T get(String key, Class<T> type) {
			byte[] value = get(key);
			return value == null ? null : decode(value, type);
		}

		long length(String key) {
			if (writes.containsKey(key)) {
				return writes.get(key).length;
			}
			return lengths.computeIfAbsent(key, name -> bucket(name).size());
		}

		void put(String key, byte[] value) {
			if (value.length == 0) {
				throw new IllegalArgumentException("Empty binary values are reserved for removed Redis checkpoint keys");
			}
			writes.put(key, value);
		}

		void put(String key, Object value) {
			put(key, json(value));
		}

		void remove(String key) {
			writes.put(key, TOMBSTONE);
		}

		private byte[] live(byte[] value) {
			return value == null || value.length == 0 ? null : value;
		}

		private boolean apply(boolean write) {
			if (write && writes.size() > MAX_WRITES) {
				throw new IllegalArgumentException("Redis checkpoint operation exceeds the atomic write limit of " + MAX_WRITES);
			}
			int checks = values.size() + lengths.size();
			if (checks == 0 && (!write || writes.isEmpty())) {
				return true;
			}
			var keys = new ArrayList<Object>();
			var args = new ArrayList<Object>();
			args.add(decimal(checks));
			values.forEach((key, raw) -> {
				keys.add(key);
				args.add(bytes(raw == null ? "missing" : "value"));
				args.add(raw == null ? TOMBSTONE : raw);
			});
			lengths.forEach((key, size) -> {
				keys.add(key);
				args.add(bytes("length"));
				args.add(decimal(size));
			});
			if (write) {
				writes.forEach((key, value) -> {
					keys.add(key);
					args.add(value);
				});
			}
			return RedisCheckpointDatabase.this.<Long>script(APPLY, RScript.ReturnType.INTEGER, keys, args.toArray()) == 1L;
		}

		private void cleanTombstones() {
			List<Object> deleted = writes.entrySet().stream().filter(entry -> entry.getValue().length == 0)
				.<Object>map(Map.Entry::getKey).toList();
			if (!deleted.isEmpty()) {
				try {
					script(CLEAN, RScript.ReturnType.INTEGER, deleted);
				}
				catch (RuntimeException ex) {
					// The commit has already removed the values. Empty markers are
					// harmless if physical key-name cleanup cannot be confirmed.
					logger.warn("Could not remove empty Redis checkpoint keys", ex);
				}
			}
		}

	}

}
