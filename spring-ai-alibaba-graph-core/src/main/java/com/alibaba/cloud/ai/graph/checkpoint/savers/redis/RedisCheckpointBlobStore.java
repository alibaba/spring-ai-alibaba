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

import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.KeyValueCheckpointBlobStore;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import io.micrometer.core.instrument.MeterRegistry;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.bytes;

/** Versioned, immutable checkpoint bodies on a Redis single primary. */
public final class RedisCheckpointBlobStore extends KeyValueCheckpointBlobStore {

	private static final String READ_BODY = """
			local header = redis.call('GET', KEYS[1])
			if not header or header == '' then return redis.error_reply('Missing Redis checkpoint body') end
			local metadata = cjson.decode(header)
			if #KEYS == 3 then
			    if redis.call('GET', KEYS[3]) ~= ARGV[1] then
			        return redis.error_reply('Redis checkpoint snapshot lease has expired')
			    end
			    local pinned = false
			    for _, id in ipairs(metadata.pins) do
			        if id == ARGV[1] then pinned = true; break end
			    end
			    if not pinned then return redis.error_reply('Redis checkpoint body was not pinned') end
			end
			local payload = redis.call('GET', KEYS[2])
			if not payload or string.len(payload) ~= metadata.size + 1 then
			    return redis.error_reply('Missing or invalid Redis checkpoint payload')
			end
			return payload
			""";

	private final RedisCheckpointDatabase database;

	public RedisCheckpointBlobStore(RedissonClient client, String namespace) {
		this(new RedisCheckpointDatabase(client), namespace);
	}

	public RedisCheckpointBlobStore(RedissonClient client, String namespace, MeterRegistry meters,
			Duration snapshotLifetime) {
		this(new RedisCheckpointDatabase(client), namespace, meters, snapshotLifetime);
	}

	private RedisCheckpointBlobStore(RedisCheckpointDatabase database, String namespace) {
		super(database, namespace);
		this.database = database;
		database.validatePrimary();
	}

	private RedisCheckpointBlobStore(RedisCheckpointDatabase database, String namespace, MeterRegistry meters,
			Duration snapshotLifetime) {
		super(database, namespace, meters, snapshotLifetime);
		this.database = database;
		database.validatePrimary();
	}

	protected static String versionPrefix(String namespace) {
		return KeyValueCheckpointBlobStore.versionPrefix(namespace);
	}

	@Override
	protected byte[] readStored(Reference ref, String lease) {
		var keys = new ArrayList<Object>(List.of(versionKey(ref), bodyKey(ref)));
		if (lease != null) {
			keys.add(readLeaseKey(lease));
		}
		return database.script(READ_BODY, RScript.ReturnType.VALUE, keys, bytes(lease == null ? "" : lease));
	}

	@Override
	public GcResult collectGarbage(Duration grace, int batchSize) {
		return (GcResult) super.collectGarbage(grace, batchSize);
	}

	@Override
	protected GcResult gcResult(boolean enabled, long candidates, long candidateBytes, long oldest, long deleted,
			long deletedBytes) {
		return new GcResult(enabled, candidates, candidateBytes, oldest, deleted, deletedBytes);
	}

	public record GcResult(boolean deletionEnabled, long candidates, long candidateBytes, long oldestCandidateSeconds,
			long deleted, long deletedBytes) implements Result {
	}

}
