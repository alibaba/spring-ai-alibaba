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
package com.alibaba.cloud.ai.graph.checkpoint.savers.mongo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.mongodb.MongoException;
import com.mongodb.MongoSocketException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.utility.DockerImageName;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoCheckpointStorageTest.config;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoCheckpointStorageTest.graph;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoCheckpointStorageTest.thread;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoReplicaSetTestSupport.awaitPrimary;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoReplicaSetTestSupport.replicaUri;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfDockerAvailable
@EnabledIf("isCI")
class MongoCheckpointFailoverTest {

	private static final Duration WAIT = Duration.ofSeconds(40);

	static boolean isCI() {
		return "true".equalsIgnoreCase(System.getProperty("CI", System.getenv("CI")));
	}

	@Test
	void aNewPrimaryResumesTheMajorityCommittedCheckpointAndItsBody() throws Exception {
		String localPorts = System.getenv("SAA_MONGO_FAILOVER_PORTS");
		if (localPorts != null) {
			var ports = List.of(localPorts.split(",")).stream().map(Integer::parseInt).toList();
			verifyFailover("127.0.0.1", ports);
			return;
		}

		try (var replica = new GenericContainer<>(DockerImageName.parse("mongo:7.0"))
				.withExposedPorts(27017, 27018, 27019).withStartupTimeout(WAIT)
				.withCommand("bash", "-euc", """
						mkdir -p /data/one /data/two /data/three
						mongod --replSet rs0 --port 27018 --bind_ip_all --dbpath /data/two --wiredTigerCacheSizeGB 0.25 --fork --logpath /tmp/two.log
						mongod --replSet rs0 --port 27019 --bind_ip_all --dbpath /data/three --wiredTigerCacheSizeGB 0.25 --fork --logpath /tmp/three.log
						exec mongod --replSet rs0 --port 27017 --bind_ip_all --dbpath /data/one --wiredTigerCacheSizeGB 0.25
						""")) {
			replica.start();
			var result = replica.execInContainer("mongosh", "--quiet", "--eval", """
					rs.initiate({_id:'rs0',members:[{_id:0,host:'localhost:27017',priority:2},
						{_id:1,host:'localhost:27018'},{_id:2,host:'localhost:27019'}]})
					""");
			assertEquals(0, result.getExitCode(), result.getStderr());
			verifyFailover(replica.getHost(), List.of(replica.getMappedPort(27017), replica.getMappedPort(27018),
					replica.getMappedPort(27019)));
		}
	}

	private static void verifyFailover(String host, List<Integer> ports) throws Exception {
		var clients = new ArrayList<MongoClient>();
		for (int port : ports) {
			clients.add(MongoClients.create(replicaUri(host, port)));
		}
		String database = "saa_failover_" + UUID.randomUUID().toString().replace("-", "");
		MongoClient primary = null;
		try {
			primary = awaitPrimary(clients, null, WAIT);
			var saver = saver(primary, database);
			var blobs = new MongoCheckpointBlobStore(primary, database, "failover");
			var run = thread("primary-switch");
			var initial = graph().compile(config(saver, blobs, "finish"));
			initial.stream(Map.of("large", "committed-before-election"), run).blockLast(WAIT);
			var source = initial.getState(run).config();
			assertTrue(saver.get(source).orElseThrow().hasExternalFormat());

			var firstPrimary = primary;
			stepDown(firstPrimary);
			primary = null;
			primary = awaitPrimary(clients, firstPrimary, WAIT);

			var metrics = new SimpleMeterRegistry();
			var coldStore = new MongoCheckpointBlobStore(primary, database, "failover", metrics, Duration.ofMinutes(5));
			var cold = graph().compile(config(saver(primary, database), coldStore, "finish"));
			assertTrue(cold.stream(Map.of(), run.withResume()).blockLast(WAIT).state().<Boolean>value("done").orElseThrow());
			assertEquals(0, metrics.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").totalAmount());
			assertEquals("committed-before-election", cold.getState(source).state().value("large").orElseThrow());
		}
		finally {
			try {
				if (primary != null) {
					primary.getDatabase(database).drop();
				}
			}
			finally {
				clients.forEach(MongoClient::close);
			}
		}
	}

	private static MongoSaver saver(MongoClient client, String database) {
		return MongoSaver.builder().client(client).databaseName(database).managedCheckpoints(true).build();
	}

	private static void stepDown(MongoClient primary) {
		try {
			primary.getDatabase("admin").runCommand(new Document("replSetStepDown", 30).append("force", true));
		}
		catch (MongoException ex) {
			if (!(ex instanceof MongoSocketException) && ex.getCode() != 11602 && ex.getCode() != 189) {
				throw ex;
			}
		}
	}

}
