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

import java.time.Duration;
import java.util.Map;

import com.github.dockerjava.api.model.ExposedPort;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.redisson.Redisson;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.utility.DockerImageName;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisCheckpointStorageTest.config;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisCheckpointStorageTest.configClient;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisCheckpointStorageTest.graph;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisCheckpointStorageTest.persistentRedis;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisCheckpointStorageTest.saver;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisCheckpointStorageTest.store;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisCheckpointStorageTest.thread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfDockerAvailable
@EnabledIf("isCI")
class RedisCheckpointRestartTest {

	private static final Duration WAIT = Duration.ofSeconds(35);

	static boolean isCI() {
		return RedisCheckpointStorageTest.isCI();
	}

	@Test
	void recoversCommittedCheckpointAndItsBodyAfterAofRestart() throws Exception {
		try (var redis = persistentRedis()) {
			redis.start();
			String uri = "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379);
			var run = thread("restart");
			var first = Redisson.create(configClient(uri));
			try {
				graph().compile(config(saver(first), store(first), "finish"))
					.stream(Map.of("large", "before-restart"), run).blockLast(WAIT);
			}
			finally {
				first.shutdown();
			}
			var docker = DockerClientFactory.instance().client();
			docker.restartContainerCmd(redis.getContainerId()).withTimeout(5).exec();
			awaitRedis(redis);
			var bindings = docker.inspectContainerCmd(redis.getContainerId()).exec().getNetworkSettings()
				.getPorts().getBindings().get(ExposedPort.tcp(6379));
			String restartedUri = "redis://" + redis.getHost() + ":" + bindings[0].getHostPortSpec();

			var cold = Redisson.create(configClient(restartedUri));
			try {
				var metrics = new SimpleMeterRegistry();
				var blobs = new RedisCheckpointBlobStore(cold, "contract", metrics, Duration.ofMinutes(5));
				var compiled = graph().compile(config(saver(cold), blobs, "finish"));
				assertTrue(compiled.stream(Map.of(), run.withResume()).blockLast(WAIT)
					.state().<Boolean>value("done").orElseThrow());
				assertEquals(0, metrics.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").totalAmount());
				assertEquals("before-restart", compiled.getState(run).state().value("large").orElseThrow());
			}
			finally {
				cold.shutdown();
			}
		}
	}

	@Test
	void managedModeRejectsARedisPrimaryThatCanEvictReferencedKeys() {
		try (var redis = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379)
				.withCommand("redis-server", "--maxmemory-policy", "allkeys-lru")) {
			redis.start();
			var client = Redisson.create(configClient("redis://" + redis.getHost() + ":" + redis.getMappedPort(6379)));
			try {
				var failure = assertThrows(IllegalArgumentException.class, () -> saver(client));
				assertTrue(failure.getMessage().contains("noeviction"));
			}
			finally {
				client.shutdown();
			}
		}
	}

	private static void awaitRedis(GenericContainer<?> redis) throws Exception {
		long deadline = System.nanoTime() + WAIT.toNanos();
		do {
			var ping = redis.execInContainer("redis-cli", "PING");
			if (ping.getExitCode() == 0 && "PONG".equals(ping.getStdout().strip())) {
				return;
			}
			Thread.sleep(100);
		}
		while (System.nanoTime() < deadline);
		throw new IllegalStateException("Redis did not restart");
	}

}
