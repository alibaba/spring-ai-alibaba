package com.alibaba.cloud.ai.durable;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.function.Consumer;

/** A single replayable transition. The host persists its return value before the next call. */
@FunctionalInterface
public interface HarnessAdapter {
    ObjectNode step(ObjectNode work, Consumer<String> preview) throws Exception;
}
