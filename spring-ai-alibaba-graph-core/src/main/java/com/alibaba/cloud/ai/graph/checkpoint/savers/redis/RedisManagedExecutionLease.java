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

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver.ExecutionLease;

import java.time.Duration;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

final class RedisManagedExecutionLease implements ExecutionLease {

	static final String CONFIG_KEY = "_REDIS_MANAGED_EXECUTION_LEASE_";
	private static final Logger logger = LoggerFactory.getLogger(RedisManagedExecutionLease.class);
	private static final Duration LIFETIME = Duration.ofSeconds(90);

	private final RedisSaver saver;
	private final RedisCheckpointDatabase database;
	private final String thread;
	private final String key;
	private final byte[] token = RedisCheckpointDatabase.bytes(UUID.randomUUID().toString());
	private final Disposable renewal;

	RedisManagedExecutionLease(RedisSaver saver, RedisCheckpointDatabase database, String thread) {
		this.saver = saver;
		this.database = database;
		this.thread = thread;
		this.key = key(thread);
		if (!database.claimLease(key, token, LIFETIME)) {
			throw new IllegalStateException("A durable graph execution is already active for thread '" + thread + "'");
		}
		renewal = Flux.interval(LIFETIME.dividedBy(3)).onBackpressureDrop()
			.concatMap(ignored -> Mono.fromCallable(this::renew).subscribeOn(Schedulers.boundedElastic()))
			.takeWhile(Boolean::booleanValue)
			.subscribe(ignored -> { }, ex -> logger.warn("Redis graph execution lease renewal stopped", ex));
	}

	static String key(String thread) {
		return RedisCheckpointDatabase.PREFIX + "execution:" + RedisCheckpointDatabase.component(thread);
	}

	boolean belongsTo(RedisSaver owner, String name) {
		return saver == owner && thread.equals(name);
	}

	byte[] token() {
		return token;
	}

	@Override
	public RunnableConfig configure(RunnableConfig config) {
		return RunnableConfig.builder(config).addMetadata(CONFIG_KEY, this).build();
	}

	private boolean renew() {
		try {
			return database.renewLease(key, token, LIFETIME);
		}
		catch (RuntimeException ex) {
			logger.warn("Could not renew Redis graph execution lease for thread '{}'", thread, ex);
			return true;
		}
	}

	@Override
	public void close() {
		renewal.dispose();
		try {
			database.releaseLease(key, token);
		}
		catch (RuntimeException ex) {
			logger.warn("Could not release Redis graph execution lease for thread '{}'; it will expire", thread, ex);
		}
	}

}
