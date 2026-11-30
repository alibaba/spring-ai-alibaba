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

import java.util.UUID;
import java.util.function.Consumer;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.PREFIX;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.bytes;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.component;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.text;

/** Publishes a frozen legacy source after every record in that source is durable. */
public final class CheckpointCutover {

	public static final String MARKER = PREFIX + "checkpoint-v1:legacy-source";

	public static final String COMPATIBILITY = "bare-state";

	private CheckpointCutover() {
	}

	public static String mode(CheckpointKeyValueDatabase database) {
		return database.transaction(CheckpointCutover::mode);
	}

	private static String mode(CheckpointKeyValueDatabase.Txn tx) {
		byte[] value = tx.get(MARKER);
		return value == null ? null : text(value);
	}

	public static String snapshot(String mode) {
		return COMPATIBILITY.equals(mode) ? null : mode;
	}

	public static void rememberCompatibility(CheckpointKeyValueDatabase database) {
		database.transaction(tx -> {
			if (mode(tx) == null) {
				tx.put(MARKER, bytes(COMPATIBILITY));
			}
			return null;
		});
	}

	public static String activate(CheckpointKeyValueDatabase database, Consumer<String> copyLegacy) {
		String current = snapshot(mode(database));
		if (current != null) {
			return current;
		}
		String candidate = UUID.randomUUID().toString();
		copyLegacy.accept(candidate);
		return database.transaction(tx -> {
			String published = snapshot(mode(tx));
			if (published != null) {
				return published;
			}
			tx.put(MARKER, bytes(candidate));
			return candidate;
		});
	}

	public static String historyKey(String snapshot, String thread) {
		return PREFIX + "state:legacy-source:" + snapshot + ":" + component(thread);
	}

	public static String metadataKey(String snapshot, String thread) {
		return PREFIX + "legacy-source:" + snapshot + ":" + component(thread);
	}

	public record LegacyMetadata(String generation, boolean released) {
	}

}
