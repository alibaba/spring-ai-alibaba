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
package com.alibaba.cloud.ai.graph.agent.flow.agent;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.agent.Agent;
import com.alibaba.cloud.ai.graph.agent.BaseAgent;
import com.alibaba.cloud.ai.graph.agent.OutputReview;
import com.alibaba.cloud.ai.graph.agent.flow.builder.FlowAgentBuilder;
import com.alibaba.cloud.ai.graph.agent.flow.builder.FlowGraphBuilder;
import com.alibaba.cloud.ai.graph.agent.flow.enums.FlowAgentEnum;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.internal.node.Node;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class SequentialAgent extends FlowAgent {

	private final Map<String, Integer> outputReviews;

	protected SequentialAgent(SequentialAgentBuilder builder) {
		super(builder.name, builder.description, builder.compileConfig, builder.subAgents, builder.stateSerializer, builder.executor, builder.hooks);
		this.outputReviews = Map.copyOf(builder.outputReviews);
	}

	/** Maximum revisions for each child whose final text requires approval. */
	public Map<String, Integer> outputReviews() {
		return outputReviews;
	}

	@Override
	public Node asNode() {
		if (!outputReviews.isEmpty()) {
			throw new IllegalArgumentException("Output review requires a top-level SequentialAgent");
		}
		return super.asNode();
	}

	@Override
	protected RunnableConfig buildNonStreamConfig(RunnableConfig config) {
		return validateRun(super.buildNonStreamConfig(config));
	}

	@Override
	protected RunnableConfig buildStreamConfig(RunnableConfig config) {
		return validateRun(super.buildStreamConfig(config));
	}

	private RunnableConfig validateRun(RunnableConfig run) {
		if (!outputReviews.isEmpty()) {
			OutputReview.validateRun(getAndCompileGraph().compileConfig, run);
		}
		return run;
	}

	public static SequentialAgentBuilder builder() {
		return new SequentialAgentBuilder();
	}

	@Override
	protected StateGraph buildSpecificGraph(FlowGraphBuilder.FlowGraphConfig config) throws GraphStateException {
		return FlowGraphBuilder.buildGraph(FlowAgentEnum.SEQUENTIAL.getType(), config);
	}

	/**
	 * Builder for creating SequentialAgent instances. Extends the common FlowAgentBuilder
	 * to provide type-safe building.
	 */
	public static class SequentialAgentBuilder extends FlowAgentBuilder<SequentialAgent, SequentialAgentBuilder> {

		private final Map<String, Integer> outputReviews = new HashMap<>();

		/**
		 * Pause before handing this child's text to the next agent. Use a tool-free
		 * ReactAgent with a dedicated, replace-only output key. Run the sequence at
		 * the top level with an explicit thread ID and a managed checkpoint saver
		 * that takes an execution lease. Only approved text enters the parent history.
		 * @param agentName name of a direct child
		 * @param maxRevisions number of rewrites allowed after the initial draft, or
		 * zero for approval only
		 * @see OutputReview
		 */
		public SequentialAgentBuilder reviewOutput(String agentName, int maxRevisions) {
			if (agentName == null || agentName.isBlank() || maxRevisions < 0) {
				throw new IllegalArgumentException("Output review requires a child name and a non-negative revision limit");
			}
			outputReviews.put(agentName, maxRevisions);
			return this;
		}

		@Override
		protected SequentialAgentBuilder self() {
			return this;
		}

		@Override
		protected void validate() {
			super.validate();
			if (!outputReviews.isEmpty() && compileConfig != null && compileConfig.checkpointSaver().isEmpty()) {
				throw new IllegalArgumentException("Output review requires a checkpoint saver on the sequence");
			}
			for (String child : outputReviews.keySet()) {
				var agent = subAgents.stream().filter(candidate -> child.equals(candidate.name())).findFirst()
						.orElseThrow(() -> new IllegalArgumentException("Unknown child for output review: " + child));
				var writer = OutputReview.validate(agent);
				if (countOutputs(subAgents, writer.getOutputKey()) != 1) {
					throw new IllegalArgumentException("Shared output key for review: " + writer.getOutputKey());
				}
			}
		}

		private static long countOutputs(List<Agent> agents, String key) {
			return agents.stream().mapToLong(agent -> {
				if (agent instanceof FlowAgent flow) {
					return countOutputs(flow.subAgents(), key);
				}
				return agent instanceof BaseAgent child && key.equals(child.getOutputKey()) ? 1 : 0;
			}).sum();
		}

		@Override
		public SequentialAgent doBuild() {
			validate();
			return new SequentialAgent(this);
		}

	}

}
