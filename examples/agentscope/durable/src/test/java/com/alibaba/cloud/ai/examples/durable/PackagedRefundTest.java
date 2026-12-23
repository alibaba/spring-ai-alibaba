/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.examples.durable;

import com.sun.net.httpserver.HttpServer;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.http.DurableHttpApi;
import io.agentscope.durable.http.DurableHttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackagedRefundTest {

	@TempDir
	Path directory;

	@Test
	void embeddedRefund() throws Exception {
		assertEquals("paid order-42", RefundExample.refund(directory));
	}

	@Test
	void separateGraphJvmNeedsNoAgentScopeJars() throws Exception {
		try (var host = RefundExample.host(directory.resolve("refund.db"))) {
			host.start();
			var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/user", exchange -> {
				try (exchange) {
					DurableHttpResponse response;
					try {
						var envelope = DurableJson.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
						response = DurableHttpResponse.result(DurableHttpApi.invoke(host, exchange,
								(request, operation, namespace, session) -> {}, envelope));
					}
					catch (Exception error) {
						response = DurableHttpResponse.error(error);
					}
					exchange.sendResponseHeaders(response.status(), response.body().length);
					exchange.getResponseBody().write(response.body());
				}
			});
			server.start();
			try {
				var classpath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
						.filter(path -> !new File(path).getName().startsWith("agentscope-"))
						.collect(Collectors.joining(File.pathSeparator));
				for (String phase : List.of("submit", "resume")) {
					var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
							"-cp", classpath, OrderGraph.class.getName(), "http://127.0.0.1:" + server.getAddress().getPort()
									+ "/user", directory.resolve("parent").toString(), phase).redirectErrorStream(true).start();
					try {
						assertTrue(process.waitFor(Duration.ofSeconds(25).toMillis(), TimeUnit.MILLISECONDS));
						String log = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
						assertEquals(0, process.exitValue(), log);
						if (phase.equals("resume")) {
							assertTrue(log.contains("paid order-42"), log);
						}
					}
					finally {
						process.destroyForcibly();
					}
				}
			}
			finally {
				server.stop(0);
			}
		}
	}
}
