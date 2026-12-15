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

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.EventType;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/** Optional timing for platform operations. No event contains request bodies or credentials. */
@Name("io.ma.ManagedStage")
@Enabled(false)
@StackTrace(false)
public final class ManagedStageTiming extends Event implements AutoCloseable {
    private static final EventType TYPE = EventType.getEventType(ManagedStageTiming.class);
    String stage;
    String identity;

    public static String requestIdentity(String key) {
        return !TYPE.isEnabled() || key == null || key.length() > 256
                ? null
                : UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    public static ManagedStageTiming start(String stage, String identity) {
        if (identity == null || !TYPE.isEnabled()) return null;
        var event = new ManagedStageTiming();
        event.stage = stage;
        event.identity = identity;
        event.begin();
        return event;
    }

    @Override
    public void close() {
        commit();
    }
}
