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
package com.alibaba.cloud.ai.graph;

import com.alibaba.cloud.ai.graph.state.AppenderChannel;
import com.alibaba.cloud.ai.graph.state.RemoveByValue;
import com.alibaba.cloud.ai.graph.state.ReplaceAllWith;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;

class AppendStrategyMutationRegressionTest {

    @Test
    void removesByEqualityWithoutStoringRemovalCommands() {
        var strategy = new AppendStrategy();
        var remove = RemoveByValue.of("Aa");
        assertEquals(List.of("BB", "Aa"), strategy.apply(List.of("BB", "Aa", "Aa"), remove));
        assertNull(strategy.apply(null, remove));
        assertEquals(List.of("new"), strategy.apply(null, List.of("new", remove)));

        var channel = AppenderChannel.of(() -> new ArrayList<>(List.of("BB", "Aa")));
        assertEquals(List.of("BB"), channel.update("items", null, remove));
        assertEquals(List.of("BB", "new"), channel.update("items", null, List.of(remove, "new")));
    }

    @Test
    void initialBatchPreservesFirstOccurrencesJustLikeAppendingToAnEmptyList() {
        var strategy = new AppendStrategy(false);
        var batch = List.of("doc2", "doc1", "doc2", "doc3", "doc1");
        var expected = List.of("doc2", "doc1", "doc3");

        assertEquals(expected, strategy.apply(List.of(), batch));
        assertEquals(expected, strategy.apply(null, batch));
        assertEquals(expected, strategy.apply(null, new ArrayDeque<>(batch)));
        assertEquals(expected, strategy.apply(null, batch.toArray()));
        assertEquals(List.of(), strategy.apply(null, List.of()));
    }

    @Test
    void initialBatchFiltersRemovalCommandsButRespectsExplicitReplacement() {
        var batch = new ArrayList<>(List.of("doc1", "doc1"));
        var strategy = new AppendStrategy(false);

        assertEquals(List.of("doc1"), strategy.apply(null, List.of("doc1", RemoveByValue.of("doc1"), "doc1")));
        assertEquals(List.of("doc1"), strategy.apply(null, batch));
        assertEquals(List.of("doc1", "doc1"), batch);
        assertEquals(batch, new AppendStrategy().apply(null, batch));
        assertEquals(batch, strategy.apply(null, ReplaceAllWith.of(batch)));
    }

    @Test
    void duplicateSearchHitsDoNotMeetTheTwoSourceThreshold() throws Exception {
        var graph = new StateGraph(() -> Map.of("sources", new AppendStrategy(false)))
                .addNode("search", node_async(state -> Map.of("sources", List.of("doc1", "doc1"))))
                .addNode("retrieveMore", node_async(state -> Map.of("sources", List.of("doc2"))))
                .addEdge(START, "search")
                .addConditionalEdges("search", edge_async(state ->
                        state.<List<String>>value("sources").orElseThrow().size() >= 2 ? "answer" : "more"),
                        Map.of("answer", END, "more", "retrieveMore"))
                .addEdge("retrieveMore", END)
                .compile();

        var result = graph.invoke(Map.of()).orElseThrow();

        assertEquals(List.of("doc1", "doc2"), result.value("sources").orElseThrow());
    }

    @Test
    void appendingAfterStrategyRegistrationPreservesPreloadedScalar() {
        var state = new OverAllState(Map.of("messages", "first"));
        state.registerKeyAndStrategy("messages", new AppendStrategy());

        state.updateState(Map.of("messages", "second"));

        assertEquals(List.of("first", "second"), state.value("messages").orElseThrow());
    }

    @Test
    void removalTreatsPreloadedScalarAsOneElement() {
        var strategy = new AppendStrategy();
        var remove = RemoveByValue.of("first");

        assertEquals(List.of(), strategy.apply("first", remove));
        assertEquals(List.of("other"), strategy.apply("other", remove));
        assertEquals(List.of("second"), strategy.apply("first", List.of(remove, "second")));
        assertNull(strategy.apply(Optional.empty(), remove));
    }

    @Test
    void batchUpdatesPreservePreloadedScalarUnlessExplicitlyReplaced() {
        var strategy = new AppendStrategy(false);

        assertEquals(List.of("first"), strategy.apply("first", List.of()));
        assertEquals(List.of("first", "second"),
                strategy.apply(Optional.of("first"), List.of("first", "second")));
        assertEquals("first", strategy.apply("first", null));
        assertEquals(List.of("second"), strategy.apply("first", ReplaceAllWith.of("second")));
    }

    @Test
    void scalarPairHonorsDuplicatePolicy() {
        assertEquals(List.of("first", "first"), new AppendStrategy().apply("first", "first"));
        assertEquals(List.of("first"), new AppendStrategy(false).apply("first", "first"));
    }

    // https://github.com/alibaba/spring-ai-alibaba/issues/4757
    @Test
    void issue4757_singleValueAppend_doesNotMutateExistingList() {
        AppendStrategy strategy = new AppendStrategy();
        List<Object> oldValues = new ArrayList<>(List.of("question"));

        Object result = strategy.apply(oldValues, "user-answer");

        assertEquals(List.of("question"), oldValues);
        assertEquals(List.of("question", "user-answer"), result);
        assertNotSame(oldValues, result);
    }
}
