/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.ma.managed.server.toolworker.durable;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class ManagedHandsLifecycleTest {
    @Test
    void drainsBothExecutionLanesBeforeClosingBorrowedResources() throws Exception {
        var worker = mock(RuntimeHands.class);
        var hands = mock(ManagedHandsExecutors.class);
        when(worker.drain(any())).thenReturn(true);
        when(hands.drain(any())).thenReturn(true);
        var lifecycle = new ManagedHandsLifecycle(worker, hands, Duration.ofSeconds(1));
        lifecycle.start();
        assertTrue(lifecycle.isRunning());
        lifecycle.stop();
        assertFalse(lifecycle.isRunning());
        var order = inOrder(worker, hands);
        order.verify(hands).start();
        order.verify(worker).start();
        order.verify(worker).drain(any());
        order.verify(hands).drain(any());
        order.verify(worker).close();
        order.verify(hands).close();
    }
}
