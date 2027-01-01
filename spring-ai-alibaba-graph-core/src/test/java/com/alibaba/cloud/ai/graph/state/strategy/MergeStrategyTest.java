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
package com.alibaba.cloud.ai.graph.state.strategy;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MergeStrategyTest {

    private final MergeStrategy strategy = new MergeStrategy();

    @Test
    void testMergeSimpleValues() {
        Object result = strategy.apply("Old", "New");
        assertEquals("New", result);
    }

    @Test
    void testMergeMaps() {
        Map<String, String> oldMap = new HashMap<>();
        oldMap.put("key1", "value1");

        Map<String, String> newMap = new HashMap<>();
        newMap.put("key2", "value2");

        Map<String, String> result = (Map<String, String>) strategy.apply(oldMap, newMap);

        assertEquals(2, result.size());
        assertEquals("value1", result.get("key1"));
        assertEquals("value2", result.get("key2"));
    }

    @Test
    void testOptionalUnwrap() {
        Object result = strategy.apply(Optional.of("Old"), Optional.of("New"));
        assertEquals("New", result);
    }

    @Test
    void testOptionalMixed() {
        Object result1 = strategy.apply(Optional.of("Old"), "New");
        assertEquals("New", result1);

        Object result2 = strategy.apply("Old", Optional.of("New"));
        assertEquals("New", result2);
    }

    @Test
    void testOptionalEmpty() {
        Object result = strategy.apply(Optional.of("Old"), Optional.empty());
        assertEquals("Old", result);

        Object result2 = strategy.apply(Optional.empty(), Optional.of("New"));
        assertEquals("New", result2);
    }

    @Test
    void testNullHandling() {
        assertEquals("Old", strategy.apply("Old", null));
        assertEquals("New", strategy.apply(null, "New"));
        assertNull(strategy.apply(null, null));
    }

    @Test
    void testMergeObjectFields() {
        PlanState oldPlan = new PlanState("Original title", "Initial thought", null);
        PlanState newPlan = new PlanState(null, "Updated thought", "Completed");

        PlanState result = (PlanState) strategy.apply(oldPlan, newPlan);

        assertNotSame(oldPlan, result);
        assertNotSame(newPlan, result);
        assertEquals("Original title", result.title);
        assertEquals("Updated thought", result.thought);
        assertEquals("Completed", result.status);
    }

    @Test
    void testMergeNestedObjectFields() {
        PlanState oldPlan = new PlanState("Original title", "Initial thought", "Running");
        oldPlan.metrics = new PlanMetrics(4, null);
        PlanState newPlan = new PlanState(null, "Updated thought", null);
        newPlan.metrics = new PlanMetrics(null, 2);

        PlanState result = (PlanState) strategy.apply(oldPlan, newPlan);

        assertEquals("Original title", result.title);
        assertEquals("Updated thought", result.thought);
        assertEquals("Running", result.status);
        assertEquals(4, result.metrics.totalSteps);
        assertEquals(2, result.metrics.completedSteps);
    }

    @Test
    void testMergeObjectMapFields() {
        PlanState oldPlan = new PlanState("Original title", null, null);
        oldPlan.metadata.put("source", "planner");
        PlanState newPlan = new PlanState(null, null, "Completed");
        newPlan.metadata.put("owner", "worker");

        PlanState result = (PlanState) strategy.apply(oldPlan, newPlan);

        assertEquals("Original title", result.title);
        assertEquals("Completed", result.status);
        assertEquals("planner", result.metadata.get("source"));
        assertEquals("worker", result.metadata.get("owner"));
    }

    @Test
    void testMergeObjectWithLinkedHashMapField() {
        OrderedPlanState oldPlan = new OrderedPlanState();
        oldPlan.title = "Original title";
        oldPlan.metadata.put("source", "planner");
        oldPlan.metadata.put("status", "running");
        OrderedPlanState update = new OrderedPlanState();
        update.metadata.put("status", "completed");
        update.metadata.put("owner", "worker");

        OrderedPlanState result = (OrderedPlanState) strategy.apply(oldPlan, update);

        assertEquals("Original title", result.title);
        assertEquals(List.of("source", "status", "owner"), List.copyOf(result.metadata.keySet()));
        assertEquals(Map.of("source", "planner", "status", "completed", "owner", "worker"), result.metadata);
        assertEquals(Map.of("source", "planner", "status", "running"), oldPlan.metadata);
        assertEquals(Map.of("status", "completed", "owner", "worker"), update.metadata);
    }

    @Test
    void plainMapFieldKeepsDistinctKeysWhenOldValueIsSorted() {
        PlanState oldPlan = new PlanState();
        oldPlan.metadata = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        oldPlan.metadata.put("A", "first");
        PlanState update = new PlanState();
        update.metadata.put("a", "second");

        PlanState result = (PlanState) strategy.apply(oldPlan, update);

        assertEquals(Map.of("A", "first", "a", "second"), result.metadata);
    }

    @Test
    void preservesSortedMapComparatorWhenUpdatingGraphState() {
        SortedPlan oldPlan = new SortedPlan();
        oldPlan.title = "Review";
        oldPlan.steps.put("B", "pending");
        SortedPlan update = new SortedPlan();
        update.steps.put("a", "done");

        var state = OverAllState.updateState(Map.of("plan", oldPlan), Map.of("plan", update),
                Map.of("plan", KeyStrategy.MERGE));
        SortedPlan result = (SortedPlan) state.get("plan");

        assertEquals("Review", result.title);
        assertEquals(List.of("a", "B"), List.copyOf(result.steps.keySet()));
        assertEquals("done", result.steps.get("A"));
        assertEquals(Map.of("B", "pending"), oldPlan.steps);
        assertEquals(Map.of("a", "done"), update.steps);
    }

    @Test
    void mergesEnumMapFieldsWithoutReplacingTheEnclosingObject() {
        WeeklyPlan oldPlan = new WeeklyPlan();
        oldPlan.title = "Review";
        oldPlan.steps.put(DayOfWeek.MONDAY, "pending");
        oldPlan.steps.put(DayOfWeek.TUESDAY, "pending");
        WeeklyPlan update = new WeeklyPlan();
        update.steps.put(DayOfWeek.MONDAY, "done");

        WeeklyPlan result = (WeeklyPlan) strategy.apply(oldPlan, update);

        assertEquals("Review", result.title);
        assertEquals(Map.of(DayOfWeek.MONDAY, "done", DayOfWeek.TUESDAY, "pending"), result.steps);
        assertEquals("pending", oldPlan.steps.get(DayOfWeek.MONDAY));
        assertEquals(Map.of(DayOfWeek.MONDAY, "done"), update.steps);
    }

    @Test
    void testKeepReplacementForObjectsWithoutNoArgsConstructor() {
        ImmutablePlanState oldPlan = new ImmutablePlanState("Original title");
        ImmutablePlanState newPlan = new ImmutablePlanState("Updated title");

        Object result = strategy.apply(oldPlan, newPlan);

        assertSame(newPlan, result);
    }

    @Test
    void testKeepReplacementForObjectsWithoutFields() {
        EmptyState oldState = new EmptyState();
        EmptyState newState = new EmptyState();

        Object result = strategy.apply(oldState, newState);

        assertSame(newState, result);
    }

    @Test
    void testIncompatibleTypes() {
        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> strategy.apply(new PlanState("Original title", null, null), new PlanMetrics(1, 0)));

        assertTrue(exception.getMessage().contains("Cannot merge incompatible types"));
    }

    private static class PlanState {

        private String title;

        private String thought;

        private String status;

        private PlanMetrics metrics;

        private Map<String, String> metadata = new HashMap<>();

        PlanState() {
        }

        PlanState(String title, String thought, String status) {
            this.title = title;
            this.thought = thought;
            this.status = status;
        }

    }

    private static class OrderedPlanState {

        private String title;

        private LinkedHashMap<String, String> metadata = new LinkedHashMap<>();

    }

    private static class SortedPlan {

        private String title;

        private SortedMap<String, String> steps = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    }

    private static class WeeklyPlan {

        private String title;

        private EnumMap<DayOfWeek, String> steps = new EnumMap<>(DayOfWeek.class);

    }

    private static class PlanMetrics {

        private Integer totalSteps;

        private Integer completedSteps;

        PlanMetrics() {
        }

        PlanMetrics(Integer totalSteps, Integer completedSteps) {
            this.totalSteps = totalSteps;
            this.completedSteps = completedSteps;
        }

    }

    private static class ImmutablePlanState {

        private final String title;

        ImmutablePlanState(String title) {
            this.title = title;
        }

    }

    private static class EmptyState {

    }
}
