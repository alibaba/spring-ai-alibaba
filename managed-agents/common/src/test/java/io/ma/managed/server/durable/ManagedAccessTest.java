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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.RecordStore;
import org.junit.jupiter.api.Test;

class ManagedAccessTest {
    private final RecordStore.Transaction tx = mock(RecordStore.Transaction.class);
    private final JsonNode policy =
            DurableJson.parse(
                    """
                    {"enabled":true,"collaborative":true,"valid_until":100,
                     "humans":{"owner":["read","invoke","approve","interact"]}}
                    """);
    private final JsonNode author =
            DurableJson.parse(
                    """
                    {"internal":false,"key_hash":"","user":"alice","grant":"first","connection":"binding"}
                    """);

    ManagedAccessTest() {
        when(tx.scope(ManagedAccess.DIRECTORY)).thenReturn(mock(RecordStore.Transaction.class));
    }

    @Test
    void dispatchRechecksOriginalGrantEvenAfterReinvitation() {
        var member =
                DurableJson.parse(
                        """
                        {"alice":{"user":"alice","role":"contributor","grant":"first","expiresAt":60}}
                        """);
        when(tx.get(ManagedAccess.MEMBERS)).thenReturn(member);
        when(tx.get(ManagedAccess.CHANNELS))
                .thenReturn(
                        DurableJson.parse(
                                """
                                {"binding":{"user":"alice","expiresAt":50}}
                                """));
        assertEquals("contributor", check("invoke"));
        assertThrows(SecurityException.class, () -> check("approve"));
        assertThrows(SecurityException.class, () -> check("interact"));
        when(tx.now()).thenReturn(50L);
        assertThrows(SecurityException.class, () -> check("read"));
        when(tx.now()).thenReturn(10L);
        when(tx.get(ManagedAccess.MEMBERS))
                .thenReturn(
                        DurableJson.parse(
                                """
                                {"alice":{"user":"alice","role":"contributor","grant":"second","expiresAt":90}}
                                """));
        assertThrows(SecurityException.class, () -> check("invoke"));
    }

    @Test
    void ownerChannelCannotManageTheSessionAndRevocationStopsDispatch() {
        var owner =
                DurableJson.parse(
                        """
                        {"internal":false,"key_hash":"","user":"owner","connection":"binding"}
                        """);
        when(tx.get(ManagedAccess.CHANNELS))
                .thenReturn(
                        DurableJson.parse(
                                """
                                {"binding":{"user":"owner","expiresAt":50}}
                                """));
        assertEquals("owner", ManagedAccess.authorize(tx, "owner", owner, policy, "invoke"));
        assertThrows(
                SecurityException.class,
                () -> ManagedAccess.authorize(tx, "owner", owner, policy, "interact"));
        when(tx.get(ManagedAccess.CHANNELS)).thenReturn(null);
        assertThrows(
                SecurityException.class,
                () -> ManagedAccess.authorize(tx, "owner", owner, policy, "invoke"));
    }

    private String check(String action) {
        return ManagedAccess.authorize(tx, "owner", author, policy, action);
    }
}
