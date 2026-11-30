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

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Base64;
import java.util.function.Function;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Internal transaction primitives shared by the key/value checkpoint backends. */
public interface CheckpointKeyValueDatabase {

	String PREFIX = "graph:checkpoint:managed:";

	String label();

	Object transactionScope();

	<T> T transaction(Function<Txn, T> action);

	Iterable<String> scan(String prefix);

	long nowMillis();

	boolean claimLease(String key, byte[] token, Duration ttl);

	boolean renewLease(String key, byte[] token, Duration ttl);

	void releaseLease(String key, byte[] token);

	default boolean sharesTransactionWith(CheckpointKeyValueDatabase other) {
		return transactionScope().equals(other.transactionScope());
	}

	/**
	 * Redis leases use native expiry. Local stores stage snapshot leases with their pins.
	 */
	default void claimSnapshot(Txn tx, String key, byte[] token, Duration ttl) {
		if (!claimLease(key, token, ttl)) {
			throw new IllegalStateException("Cannot allocate checkpoint body lease");
		}
	}

	interface Txn {

		byte[] get(String key);

		long length(String key);

		void put(String key, byte[] value);

		void remove(String key);

		default <T> T get(String key, Class<T> type) {
			byte[] value = get(key);
			return value == null ? null : decode(value, type);
		}

		default void put(String key, Object value) {
			put(key, json(value));
		}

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

	static byte[] json(Object value) {
		try {
			return Json.MAPPER.writeValueAsBytes(value);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot encode checkpoint metadata", ex);
		}
	}

	static <T> T decode(byte[] value, Class<T> type) {
		try {
			return Json.MAPPER.readValue(value, type);
		}
		catch (IOException ex) {
			throw new UncheckedIOException("Cannot read checkpoint metadata", ex);
		}
	}

	final class Json {

		private static final ObjectMapper MAPPER = new ObjectMapper();

		private Json() {
		}

	}

}
