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

package com.alibaba.cloud.ai.agent.studio.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

final class StudioJsonSupport {

	private StudioJsonSupport() {
	}

	static ObjectMapper newMapper() {
		return new ObjectMapper().findAndRegisterModules();
	}

	static String errorJson(ObjectMapper mapper, Throwable error) throws JsonProcessingException {
		String errorMessage = error.getMessage() != null ? error.getMessage() : "Unknown error occurred";
		String errorType = error.getClass().getSimpleName();
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("error", true);
		payload.put("errorType", errorType);
		payload.put("errorMessage", errorMessage);
		return mapper.writeValueAsString(payload);
	}

}
