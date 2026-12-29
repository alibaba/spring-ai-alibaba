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

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver.ExecutionLease;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

public final class KeyValueExecutionLease implements ExecutionLease {

	private static final String CONFIG_KEY = "_KEY_VALUE_EXECUTION_LEASE_";

	private static final Logger logger = LoggerFactory.getLogger(KeyValueExecutionLease.class);

	private static final Duration LIFETIME = Duration.ofSeconds(90);

	private final Object saver;

	private final CheckpointKeyValueDatabase database;

	private final String thread;

	private final String key;

	private final byte[] token = CheckpointKeyValueDatabase.bytes(UUID.randomUUID().toString());

	private final Disposable renewal;

	public KeyValueExecutionLease(Object saver, CheckpointKeyValueDatabase database, String thread) {
		this.saver = saver;
		this.database = database;
		this.thread = thread;
		this.key = key(thread);
		if (!database.claimLease(key, token, LIFETIME)) {
			throw new IllegalStateException("A durable graph execution is already active for thread '" + thread + "'");
		}
		renewal = Flux.interval(LIFETIME.dividedBy(3))
			.onBackpressureDrop()
			.concatMap(ignored -> Mono.fromCallable(this::renew).subscribeOn(Schedulers.boundedElastic()))
			.takeWhile(Boolean::booleanValue)
			.subscribe(ignored -> {
			}, ex -> logger.warn("Checkpoint execution lease renewal stopped", ex));
	}

	public static String key(String thread) {
		return CheckpointKeyValueDatabase.PREFIX + "execution:" + CheckpointKeyValueDatabase.component(thread);
	}

	public static void fence(Object saver, CheckpointKeyValueDatabase.Txn tx, RunnableConfig config, String thread) {
		var actual = tx.get(key(thread));
		var lease = config.metadata(CONFIG_KEY)
			.filter(KeyValueExecutionLease.class::isInstance)
			.map(KeyValueExecutionLease.class::cast)
			.filter(candidate -> candidate.saver == saver && candidate.thread.equals(thread))
			.orElse(null);
		if (lease == null) {
			if (actual != null) {
				throw new IllegalStateException(
						"A durable graph execution is already active for thread '" + thread + "'");
			}
		}
		else if (!Arrays.equals(actual, lease.token)) {
			throw new IllegalStateException(
					"The graph execution lease for thread '" + thread + "' has expired or been replaced");
		}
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
			logger.warn("Could not renew Checkpoint execution lease for thread '{}'", thread, ex);
			return true;
		}
	}

	@Override
	public void close() {
		renewal.dispose();
		// Reactor may cancel on the interrupted worker itself. NIO closes an
		// interrupted channel before the lease removal reaches the manifest.
		boolean interrupted = Thread.interrupted();
		try {
			try {
				database.releaseLease(key, token);
			}
			catch (UncheckedIOException ex) {
				if (!Thread.interrupted()) {
					throw ex;
				}
				// Cancellation raced the write. Retrying once with the same token
				// cannot release a lease acquired by a subsequent execution.
				interrupted = true;
				database.releaseLease(key, token);
			}
		}
		catch (RuntimeException ex) {
			logger.warn("Could not release Checkpoint execution lease for thread '{}'; it will expire", thread, ex);
		}
		finally {
			if (interrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

}
