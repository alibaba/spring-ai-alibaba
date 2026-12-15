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

import java.time.Duration;
import org.springframework.context.SmartLifecycle;

/** Drain before Spring destroys the borrowed clients and stores. Shutdown never cancels effects. */
final class ManagedHandsLifecycle implements SmartLifecycle {
    private final RuntimeHands worker;
    private final ManagedHandsExecutors hands;
    private final Duration timeout;
    private volatile boolean running;

    ManagedHandsLifecycle(RuntimeHands worker, ManagedHandsExecutors hands, Duration timeout) {
        if (timeout.isNegative())
            throw new IllegalArgumentException("Negative Hands drain timeout");
        this.worker = worker;
        this.hands = hands;
        this.timeout = timeout;
    }

    public void start() {
        hands.start();
        worker.start();
        running = true;
    }

    public boolean isRunning() {
        return running;
    }

    public void stop() {
        running = false;
        long deadline = System.nanoTime() + timeout.toNanos();
        try {
            boolean drained = worker.drain(timeout);
            drained &= hands.drain(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
            if (!drained)
                System.getLogger(ManagedHandsLifecycle.class.getName())
                        .log(
                                System.Logger.Level.WARNING,
                                "Hands drain deadline reached; durable work remains recoverable");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            worker.close();
            hands.close();
        }
    }
}
