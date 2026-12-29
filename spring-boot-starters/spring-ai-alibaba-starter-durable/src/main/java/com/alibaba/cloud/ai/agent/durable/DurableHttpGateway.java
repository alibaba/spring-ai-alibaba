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
package com.alibaba.cloud.ai.agent.durable;

import com.networknt.schema.InputFormat;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;

/** HTTP transport for the exact Durable user route. Does not load AgentScope classes. */
public final class DurableHttpGateway implements DurableGateway {

	private static final String VERSION = "durable.v1";

	private static final String ID = "https://agentscope.io/durable/v1/schema.json";

	private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
			.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

	private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDefaultDialect(
			SpecificationVersion.DRAFT_2020_12, builder -> builder.schemas(Map.of(ID, schema())));

	private final URI endpoint;

	private final HttpClient client;

	private final Duration timeout;

	private final Consumer<HttpRequest.Builder> headers;

	public DurableHttpGateway(URI endpoint) {
		this(endpoint, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
				Duration.ofSeconds(30), request -> {});
	}

	public DurableHttpGateway(URI endpoint, HttpClient client, Duration timeout, Consumer<HttpRequest.Builder> headers) {
		this.endpoint = endpoint;
		this.client = client;
		this.timeout = timeout;
		this.headers = headers;
	}

	@Override
	public JsonNode invoke(String operation, JsonNode payload) {
		var envelope = JSON.createObjectNode().put("version", VERSION).put("operation", operation);
		envelope.set("payload", payload);
		requirePortableNumbers(envelope);
		byte[] body = JSON.writeValueAsBytes(envelope);
		if (body.length > 16 * 1024 * 1024 || !valid("userRequest", envelope)) {
			throw new Failure("INVALID", "Invalid Durable request for " + operation, null);
		}
		var request = HttpRequest.newBuilder(this.endpoint).timeout(this.timeout)
				.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
		this.headers.accept(request);
		try {
			var response = this.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
			var reply = JSON.readTree(response.body());
			if (reply.has("version") && !VERSION.equals(reply.path("version").asString())) {
				throw new Failure("INCOMPATIBLE", "Unknown Durable version, outcome unconfirmed", null);
			}
			try {
				requirePortableNumbers(reply);
			}
			catch (Failure ex) {
				throw new Failure("UNAVAILABLE", "Non-portable response, outcome unconfirmed", ex);
			}
			if (response.statusCode() == 200 && valid("user_" + operation + "Response", reply)) {
				return reply.get("result");
			}
			if (response.statusCode() >= 400 && valid("error", reply)) {
				throw new Failure(reply.get("code").asString(), reply.get("message").asString(), null);
			}
			throw new Failure("UNAVAILABLE", "Invalid Durable response, outcome unconfirmed", null);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new Failure("UNAVAILABLE", "Interrupted, outcome unconfirmed", ex);
		}
		catch (Failure ex) {
			throw ex;
		}
		catch (IOException | RuntimeException ex) {
			throw new Failure("UNAVAILABLE", "Durable HTTP outcome unconfirmed", ex);
		}
	}

	private static void requirePortableNumbers(JsonNode node) {
		if (node.isNumber()) {
			double value = node.doubleValue();
			if (!Double.isFinite(value) || BigDecimal.valueOf(value).compareTo(node.decimalValue()) != 0) {
				throw new Failure("INVALID", "Use strings for exact values outside the JSON number range", null);
			}
		}
		else if (node.isContainer()) {
			node.forEach(DurableHttpGateway::requirePortableNumbers);
		}
	}

	private static boolean valid(String definition, JsonNode value) {
		return SCHEMAS.getSchema(SchemaLocation.of(ID + "#/$defs/" + definition))
				.validate(value.toString(), InputFormat.JSON).isEmpty();
	}

	private static String schema() {
		try (var stream = DurableHttpGateway.class.getResourceAsStream("/META-INF/saa/durable-protocol/schema.json")) {
			if (stream == null) {
				throw new IllegalStateException("Missing Durable schema");
			}
			return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

}
