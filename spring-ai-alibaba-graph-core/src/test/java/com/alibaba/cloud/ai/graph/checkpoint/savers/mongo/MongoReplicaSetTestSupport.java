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
import java.util.List;

import com.mongodb.MongoSocketException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.client.MongoClient;
import org.bson.Document;

final class MongoReplicaSetTestSupport {

	private MongoReplicaSetTestSupport() {
	}

	static String replicaUri(String host, int port) {
		return "mongodb://" + host + ":" + port + "/?directConnection=true&replicaSet=rs0&serverSelectionTimeoutMS=5000";
	}

	static MongoClient awaitPrimary(List<MongoClient> clients, MongoClient previous, Duration wait) throws InterruptedException {
		long deadline = System.nanoTime() + wait.toNanos();
		do {
			for (var candidate : clients) {
				if (candidate == previous) {
					continue;
				}
				try {
					if (candidate.getDatabase("admin").runCommand(new Document("hello", 1))
						.getBoolean("isWritablePrimary", false)) {
						return candidate;
					}
				}
				catch (MongoSocketException | MongoTimeoutException ex) {
					// Connections can be unavailable while the set elects another primary.
				}
			}
			Thread.sleep(200);
		}
		while (System.nanoTime() < deadline);
		throw new IllegalStateException("MongoDB replica set did not elect a primary");
	}

}
