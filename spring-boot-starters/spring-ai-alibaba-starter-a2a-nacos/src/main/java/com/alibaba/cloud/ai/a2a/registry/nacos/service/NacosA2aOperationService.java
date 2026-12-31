/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.alibaba.cloud.ai.a2a.registry.nacos.service;

import java.net.URI;

import com.alibaba.cloud.ai.a2a.autoconfigure.A2aServerProperties;
import com.alibaba.cloud.ai.a2a.core.route.MultiAgentJsonRpcRouterProvider;
import com.alibaba.cloud.ai.a2a.core.route.MultiAgentRequestRouter;
import com.alibaba.cloud.ai.a2a.core.server.JsonRpcA2aRequestHandler;
import com.alibaba.cloud.ai.a2a.registry.nacos.properties.NacosA2aProperties;
import com.alibaba.cloud.ai.a2a.registry.nacos.register.NacosA2aRegistryProperties;
import com.alibaba.cloud.ai.a2a.registry.nacos.utils.AgentCardConverterUtil;

import com.alibaba.nacos.api.ai.A2aService;
import com.alibaba.nacos.api.ai.constant.AiConstants;
import com.alibaba.nacos.api.ai.model.a2a.AgentCard;
import com.alibaba.nacos.api.ai.model.a2a.AgentEndpoint;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.exception.runtime.NacosRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Nacos operation service for A2A.
 *
 * @author xiweng.yy
 */
public class NacosA2aOperationService {

	private static final Logger LOGGER = LoggerFactory.getLogger(NacosA2aOperationService.class);

	private final A2aService a2aService;

	private final NacosA2aProperties nacosA2aProperties;

	private final A2aServerProperties a2aServerProperties;

	private final NacosA2aRegistryProperties nacosA2aRegistryProperties;

	private final MultiAgentRequestRouter multiAgentRequestRouter;

	/**
	 * Create a service for single-agent mode, where the agent is served on the configured
	 * {@code messageUrl}.
	 */
	public NacosA2aOperationService(A2aService a2aService, NacosA2aProperties nacosA2aProperties,
			A2aServerProperties a2aServerProperties, NacosA2aRegistryProperties nacosA2aRegistryProperties) {
		this(a2aService, nacosA2aProperties, a2aServerProperties, nacosA2aRegistryProperties, null);
	}

	/**
	 * Create a service for single-agent or multi-agent mode.
	 * @param multiAgentRequestRouter the router of multi-agent mode, in which each agent
	 * is served on its own path instead of the single configured {@code messageUrl};
	 * {@code null} in single-agent mode
	 */
	public NacosA2aOperationService(A2aService a2aService, NacosA2aProperties nacosA2aProperties,
			A2aServerProperties a2aServerProperties, NacosA2aRegistryProperties nacosA2aRegistryProperties,
			MultiAgentRequestRouter multiAgentRequestRouter) {
		this.a2aService = a2aService;
		this.nacosA2aProperties = nacosA2aProperties;
		this.a2aServerProperties = a2aServerProperties;
		this.nacosA2aRegistryProperties = nacosA2aRegistryProperties;
		this.multiAgentRequestRouter = multiAgentRequestRouter;
	}

	public void registerAgent(io.a2a.spec.AgentCard agentCard) {
		AgentCard nacosAgentCard = AgentCardConverterUtil.convertToNacosAgentCard(agentCard);
		try {
			tryReleaseAgentCard(nacosAgentCard);
			registerEndpoint(nacosAgentCard, resolveEndpointPath(agentCard));
		}
		catch (NacosException e) {
			LOGGER.error("Register agent card {} to Nacos failed,", agentCard.name(), e);
			throw new NacosRuntimeException(e.getErrCode(), e.getErrMsg());
		}
	}

	private void tryReleaseAgentCard(AgentCard agentCard) throws NacosException {
		LOGGER.info("Register agent card {} to Nacos namespace {}. ", agentCard.getName(),
				nacosA2aProperties.getNamespace());
		a2aService.releaseAgentCard(agentCard, AiConstants.A2a.A2A_ENDPOINT_TYPE_SERVICE,
				nacosA2aRegistryProperties.isRegisterAsLatest());
		LOGGER.info("Register agent card {} to Nacos namespace {} successfully. ", agentCard.getName(),
				nacosA2aProperties.getNamespace());
	}

	private void registerEndpoint(AgentCard agentCard, String path) throws NacosException {
		AgentEndpoint endpoint = new AgentEndpoint();
		endpoint.setVersion(agentCard.getVersion());
		endpoint.setPath(path);
		endpoint.setTransport(agentCard.getPreferredTransport());
		endpoint.setAddress(a2aServerProperties.getAddress());
		endpoint.setPort(a2aServerProperties.getPort());
		a2aService.registerAgentEndpoint(agentCard.getName(), endpoint);
	}

	/**
	 * The endpoint is registered with this service's own address and port, so its path
	 * must be the route served locally, whatever public URL the card advertises (e.g. a
	 * gateway). A single agent is served on the configured {@code messageUrl}. In
	 * multi-agent mode each agent is served on the multi-agent message route of the key
	 * its handler is registered under.
	 */
	private String resolveEndpointPath(io.a2a.spec.AgentCard agentCard) {
		if (multiAgentRequestRouter == null) {
			return a2aServerProperties.getMessageUrl();
		}
		String agentKey = findLocalAgentKey(agentCard);
		if (agentKey != null) {
			// Expand the route template of the router itself; the key is encoded as one
			// path segment, the form in which a request has to carry it.
			return UriComponentsBuilder.fromPath(MultiAgentJsonRpcRouterProvider.MULTI_AGENT_MESSAGE_URL)
				.encode()
				.buildAndExpand(agentKey)
				.getPath();
		}
		LOGGER.warn("Agent card {} is not served by a local multi-agent handler, registering the path of its URL",
				agentCard.name());
		return resolveCardUrlPath(agentCard.url());
	}

	/**
	 * Find the key under which the multi-agent router serves the given card. The card
	 * instance itself is preferred, so that agents sharing a name keep their own route;
	 * a card with the same name is accepted otherwise.
	 * @return the agent key, or {@code null} if no local handler serves the card
	 */
	private String findLocalAgentKey(io.a2a.spec.AgentCard agentCard) {
		String sameNameKey = null;
		for (String agentKey : multiAgentRequestRouter.getAgentNames()) {
			JsonRpcA2aRequestHandler handler = multiAgentRequestRouter.getHandler(agentKey);
			io.a2a.spec.AgentCard servedCard = handler != null ? handler.getAgentCard() : null;
			if (servedCard == null) {
				continue;
			}
			if (servedCard == agentCard) {
				return agentKey;
			}
			if (sameNameKey == null && servedCard.name().equals(agentCard.name())) {
				sameNameKey = agentKey;
			}
		}
		return sameNameKey;
	}

	private String resolveCardUrlPath(String url) {
		if (StringUtils.hasText(url)) {
			try {
				String path = URI.create(url).getRawPath();
				if (StringUtils.hasText(path)) {
					return path;
				}
			}
			catch (IllegalArgumentException e) {
				LOGGER.warn("Failed to parse agent card URL '{}', falling back to configured messageUrl", url, e);
			}
		}
		return a2aServerProperties.getMessageUrl();
	}

}
