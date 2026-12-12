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

package com.alibaba.cloud.ai.a2a.registry.nacos.discovery;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.alibaba.cloud.ai.a2a.registry.nacos.utils.AgentCardConverterUtil;
import com.alibaba.cloud.ai.graph.agent.a2a.AgentCardProvider;
import com.alibaba.cloud.ai.graph.agent.a2a.AgentCardWrapper;

import com.alibaba.nacos.api.ai.A2aService;
import com.alibaba.nacos.api.ai.listener.AbstractNacosAgentCardListener;
import com.alibaba.nacos.api.ai.listener.NacosAgentCardEvent;
import com.alibaba.nacos.api.ai.model.a2a.AgentCard;
import com.alibaba.nacos.api.exception.NacosException;
import com.alibaba.nacos.api.exception.runtime.NacosRuntimeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.util.JsonHelper;

/**
 * Implementation of AgentCardProvider for getting agent card from nacos a2a
 * registry.
 *
 * @author xiweng.yy
 */
public class NacosAgentCardProvider implements AgentCardProvider {

	private static final JsonHelper JSON = new JsonHelper();

	private static final Logger LOGGER = LoggerFactory.getLogger(NacosAgentCardProvider.class);

	private final A2aService a2aService;

	private final Map<String, AgentCardWrapper> agentCards = new ConcurrentHashMap<>();

	private final Map<String, Object> refreshLocks = new ConcurrentHashMap<>();

	private volatile AgentCardWrapper agentCard;

	public NacosAgentCardProvider(A2aService a2aService) {
		this.a2aService = a2aService;
	}

	@Override
	public AgentCardWrapper getAgentCard() {
		AgentCardWrapper current = this.agentCard;
		if (null == current) {
			throw new IllegalStateException("Please use getAgentCard(agentName) first.");
		}
		return current;
	}

	/**
	 * Get the agent card registered in Nacos under the given name.
	 *
	 * <p>
	 * Nacos is queried on every call: its client does not notify listeners when a card
	 * is removed, and it pushes a changed card only after its next poll. A card that is
	 * no longer registered is therefore reported like an unknown name, and a card that
	 * is registered again is returned with its current endpoints. The wrapper and the
	 * Nacos subscription are created once per name and kept, so a wrapper handed out
	 * earlier follows the card too. Concurrent lookups of the same name query Nacos one
	 * after the other.
	 * </p>
	 * @param agentName agent name
	 * @return agent card, the same wrapper for the same name
	 * @throws NacosRuntimeException if Nacos has no card for the name or the query fails
	 */
	@Override
	public AgentCardWrapper getAgentCard(String agentName) {
		AgentCardWrapper wrapper = this.agentCards.get(agentName);
		if (null == wrapper) {
			wrapper = this.agentCards.computeIfAbsent(agentName, name -> {
				AgentCardWrapper cardWrapper = new NacosAgentCardWrapper(queryAgentCard(name));
				AbstractNacosAgentCardListener listener = new AbstractNacosAgentCardListener() {
					@Override
					public void onEvent(NacosAgentCardEvent event) {
						AgentCard newAgentCard = event.getAgentCard();
						if (LOGGER.isDebugEnabled()) {
							LOGGER.debug("Received new Agent Card: {}", JSON.toJson(newAgentCard));
						}
						if (null != newAgentCard) {
							synchronized (cardWrapper) {
								cardWrapper.setAgentCard(AgentCardConverterUtil.convertToA2aAgentCard(newAgentCard));
							}
						}
					}
				};
				try {
					a2aService.subscribeAgentCard(name, listener);
					return cardWrapper;
				}
				catch (NacosException e) {
					// The Nacos client may have registered the listener before the
					// subscription failed; the wrapper of this attempt is discarded.
					try {
						a2aService.unsubscribeAgentCard(name, listener);
					}
					catch (Exception ex) {
						LOGGER.debug("Failed to remove the listener of agent card {}", name, ex);
					}
					throw new NacosRuntimeException(e.getErrCode(), e.getErrMsg());
				}
			});
		}
		else {
			refreshAgentCard(agentName, wrapper);
		}
		this.agentCard = wrapper;
		return wrapper;
	}

	private void refreshAgentCard(String agentName, AgentCardWrapper wrapper) {
		// One refresh per name at a time, so that answers are applied in the order the
		// queries were made and an older answer never replaces a newer one. The
		// listener takes only the wrapper monitor, which is not held during the query.
		synchronized (this.refreshLocks.computeIfAbsent(agentName, name -> new Object())) {
			io.a2a.spec.AgentCard known;
			synchronized (wrapper) {
				known = wrapper.getAgentCard();
			}
			io.a2a.spec.AgentCard current = queryAgentCard(agentName);
			synchronized (wrapper) {
				// Keep a card the listener applied while the query was in flight: Nacos
				// does not push that card again, but it does push whatever is newer
				// than it.
				if (wrapper.getAgentCard() == known) {
					wrapper.setAgentCard(current);
				}
			}
		}
	}

	private io.a2a.spec.AgentCard queryAgentCard(String agentName) {
		AgentCard nacosAgentCard;
		try {
			nacosAgentCard = a2aService.getAgentCard(agentName);
		}
		catch (NacosException e) {
			throw new NacosRuntimeException(e.getErrCode(), e.getErrMsg());
		}
		if (null == nacosAgentCard) {
			throw new NacosRuntimeException(NacosException.NOT_FOUND, "Agent card not found: " + agentName);
		}
		return AgentCardConverterUtil.convertToA2aAgentCard(nacosAgentCard);
	}

	@Override
	public boolean supportGetAgentCardByName() {
		return true;
	}

}
