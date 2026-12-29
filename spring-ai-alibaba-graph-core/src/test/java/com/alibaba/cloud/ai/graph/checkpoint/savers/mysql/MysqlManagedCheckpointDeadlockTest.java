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
package com.alibaba.cloud.ai.graph.checkpoint.savers.mysql;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.mysql.cj.jdbc.MysqlDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.MySQLContainer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Several saver instances (like several application pods) save checkpoints at the same time with managed
 * checkpoints enabled. InnoDB can pick one of them as a deadlock victim, and the saver has to run that
 * transaction again instead of failing the graph.
 */
@EnabledIfDockerAvailable
@EnabledIf(value = "isCI", disabledReason = "this test is designed to run only in the GitHub CI environment.")
@Testcontainers
class MysqlManagedCheckpointDeadlockTest {

	private static final Logger log = LoggerFactory.getLogger(MysqlManagedCheckpointDeadlockTest.class);

	protected static final String MYSQL_IMAGE_NAME = "mysql:8.0";

	protected static MysqlDataSource DATA_SOURCE;

	protected static MySQLContainer<?> mysqlContainer;

	private static boolean isCI() {
		return "true".equalsIgnoreCase(System.getProperty("CI", System.getenv("CI")));
	}

	@BeforeAll
	public static void setup() {
		try {
			DATA_SOURCE = new MysqlDataSource();
			String urlFromEnv = System.getenv("MYSQL_JDBC_URL");
			if (urlFromEnv == null) {
				@SuppressWarnings("resource")
				MySQLContainer<?> container = new MySQLContainer<>(MYSQL_IMAGE_NAME)
					.withCommand("--log-bin-trust-function-creators=1")
					.withDatabaseName("testdb")
					.withUsername("testuser")
					.withPassword("testpwd");
				container.start();
				mysqlContainer = container;
				initDataSource(DATA_SOURCE, mysqlContainer.getJdbcUrl(), mysqlContainer.getUsername(),
						mysqlContainer.getPassword());
			}
			else {
				initDataSource(DATA_SOURCE, urlFromEnv, System.getenv("MYSQL_JDBC_USER"),
						System.getenv("MYSQL_JDBC_PASSWORD"));
			}
		}
		catch (Exception exception) {
			throw new AssertionError(exception);
		}
	}

	@AfterAll
	public static void tearDown() {
		if (mysqlContainer != null) {
			mysqlContainer.close();
		}
	}

	static void initDataSource(MysqlDataSource dataSource, String url, String username, String password) {
		dataSource.setURL(url);
		dataSource.setUser(username);
		dataSource.setPassword(password);
	}

	private static RunnableConfig config(String threadName) {
		return RunnableConfig.builder().threadId(threadName).build();
	}

	private static RunnableConfig config(String threadName, String checkpointId) {
		return RunnableConfig.builder().threadId(threadName).checkPointId(checkpointId).build();
	}

	private static Checkpoint checkpoint(String id, String value) {
		Checkpoint.Builder builder = Checkpoint.builder()
			.nodeId("agent_1")
			.nextNodeId(StateGraph.END)
			.state(Map.of("value", value));
		if (id != null) {
			builder.id(id);
		}
		return builder.build();
	}

	/**
	 * One saver per "replica". Every replica runs "first checkpoint, then an update of that checkpoint
	 * that keeps or changes its id, then release" for several rounds, all replicas at the same time.
	 * @return the failures of the replicas
	 */
	private List<Throwable> runOnce(boolean reuseThreadName, boolean newIdOnUpdate) throws Exception {
		int replicas = 8;
		int rounds = 15;
		MysqlSaver[] savers = new MysqlSaver[replicas];
		for (int i = 0; i < replicas; i++) {
			savers[i] = MysqlSaver.builder()
				.createOption(i == 0 ? CreateOption.CREATE_OR_REPLACE : CreateOption.CREATE_IF_NOT_EXISTS)
				.managedCheckpoints(true)
				.dataSource(DATA_SOURCE)
				.build();
		}

		ExecutorService executor = Executors.newFixedThreadPool(replicas);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<Void>> results = new ArrayList<>();
		try {
			for (int i = 0; i < replicas; i++) {
				MysqlSaver saver = savers[i];
				String replicaThreadName = "concurrent-thread-" + i;
				results.add(executor.submit(() -> {
					start.await();
					for (int round = 0; round < rounds; round++) {
						String threadName = reuseThreadName ? replicaThreadName : replicaThreadName + "-" + round;
						String firstCheckpointId = saver.put(config(threadName), checkpoint(null, "first-" + round))
							.checkPointId()
							.orElseThrow();
						String laterCheckpointId = newIdOnUpdate ? null : firstCheckpointId;
						saver.put(config(threadName, firstCheckpointId), checkpoint(laterCheckpointId, "second-" + round));
						saver.release(config(threadName));
					}
					return null;
				}));
			}
			start.countDown();
			List<Throwable> failures = new ArrayList<>();
			for (Future<Void> result : results) {
				try {
					result.get(120, TimeUnit.SECONDS);
				}
				catch (ExecutionException failure) {
					failures.add(failure.getCause());
				}
			}
			return failures;
		}
		finally {
			executor.shutdownNow();
		}
	}

	private void assertNoFailures(String scenario, boolean reuseThreadName, boolean newIdOnUpdate) throws Exception {
		int iterations = 5;
		int failedIterations = 0;
		StringBuilder details = new StringBuilder();
		for (int i = 1; i <= iterations; i++) {
			List<Throwable> failures = runOnce(reuseThreadName, newIdOnUpdate);
			if (!failures.isEmpty()) {
				failedIterations++;
				details.append("iteration ").append(i).append(": ").append(failures.size())
					.append(" replica(s) failed, first: ").append(failures.get(0)).append("; ");
			}
		}
		log.info("SCENARIO [{}]: {} of {} iterations failed. {}", scenario, failedIterations, iterations, details);
		assertTrue(failedIterations == 0, scenario + " failed in " + failedIterations + " of " + iterations
				+ " iterations. " + details);
	}

	@Test
	void distinctThreadNamesKeepCheckpointId() throws Exception {
		assertNoFailures("distinct thread names, update keeps the checkpoint id", false, false);
	}

	@Test
	void distinctThreadNamesChangeCheckpointId() throws Exception {
		assertNoFailures("distinct thread names, update changes the checkpoint id", false, true);
	}

	@Test
	void reusedThreadNamesKeepCheckpointId() throws Exception {
		assertNoFailures("reused thread names, update keeps the checkpoint id", true, false);
	}

	@Test
	void reusedThreadNamesChangeCheckpointId() throws Exception {
		assertNoFailures("reused thread names, update changes the checkpoint id", true, true);
	}

}
