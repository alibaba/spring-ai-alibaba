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
package io.ma.managed.server.durable;

import io.agentscope.durable.DurableTypes.LiveEvent;
import io.agentscope.durable.LiveEvents;
import io.agentscope.extensions.redis.durable.RedisLiveEvents;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulConnection;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.core.env.Environment;

/** Owns the optional, non-persistent live event transport for one process. */
public final class ManagedLiveEvents implements AutoCloseable {
    private final LiveEvents transport;
    private final RedisClient client;
    private final StatefulConnection<String, String> publisher;
    private final StatefulConnection<String, String> subscriber;

    private ManagedLiveEvents(
            LiveEvents transport,
            RedisClient client,
            StatefulConnection<String, String> publisher,
            StatefulConnection<String, String> subscriber) {
        this.transport = transport;
        this.client = client;
        this.publisher = publisher;
        this.subscriber = subscriber;
    }

    public static ManagedLiveEvents combined(Environment env) {
        return open(env, true);
    }

    private static ManagedLiveEvents open(Environment env, boolean subscribe) {
        String endpoint = env.getProperty("managed-agents.durable.live-events-redis-uri");
        if (endpoint == null || endpoint.isBlank())
            return new ManagedLiveEvents(LiveEvents.local(), null, null, null);
        String channel =
                env.getProperty(
                        "managed-agents.durable.live-events-channel",
                        "managed-durable:live-events");
        var client = RedisClient.create(endpoint);
        try {
            var publisher = client.connect();
            var subscriber = subscribe ? client.connectPubSub() : null;
            return new ManagedLiveEvents(
                    new RedisLiveEvents(channel, publisher.sync(), subscriber),
                    client,
                    publisher,
                    subscriber);
        } catch (RuntimeException failure) {
            client.shutdown();
            throw failure;
        }
    }

    /** A separate Hands process opens its optional display connection on the preview sender. */
    public static ManagedLiveEvents handsPublisher(Environment env) {
        String uri = env.getProperty("managed-agents.durable.live-events-redis-uri");
        if (uri == null || uri.isBlank()) return new ManagedLiveEvents(null, null, null, null);
        return new ManagedLiveEvents(new HandsPublisher(env), null, null, null);
    }

    private static final class HandsPublisher implements LiveEvents, AutoCloseable {
        private final Environment env;
        private ManagedLiveEvents delegate;
        private long retryAfter;
        private boolean closed;

        HandsPublisher(Environment env) {
            this.env = env;
        }

        @Override
        public synchronized void publish(LiveEvent event) {
            if (closed) return;
            if (delegate == null) {
                if (retryAfter != 0 && System.nanoTime() - retryAfter < 0) return;
                try {
                    delegate = open(env, false);
                } catch (RuntimeException unavailable) {
                    retryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    return;
                }
            }
            delegate.transport().publish(event);
        }

        @Override
        public AutoCloseable subscribe(Consumer<LiveEvent> listener) {
            throw new UnsupportedOperationException("Hands publishes live events");
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (delegate != null) delegate.close();
        }
    }

    public LiveEvents transport() {
        return transport;
    }

    @Override
    public void close() {
        if (transport instanceof HandsPublisher hands) hands.close();
        if (transport instanceof RedisLiveEvents redis) {
            try {
                redis.close();
            } finally {
                try {
                    try {
                        if (subscriber != null) subscriber.close();
                    } finally {
                        publisher.close();
                    }
                } finally {
                    client.shutdown();
                }
            }
        }
    }
}
