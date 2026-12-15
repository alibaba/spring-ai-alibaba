/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import java.sql.DriverManager;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.mock.env.MockEnvironment;

class ManagedStoresTest {
    @Test
    @EnabledIfSystemProperty(named = "durable.test.jdbcUrl", matches = "jdbc:postgresql:.+")
    void boundsConcurrentBorrowsAndReusesAConnectionAfterTheTransactionReturns() throws Exception {
        String url = System.getProperty("durable.test.jdbcUrl");
        String schema = "managed_pool_" + UUID.randomUUID().toString().replace("-", "");
        try (var admin = DriverManager.getConnection(url);
                var sql = admin.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
            var env =
                    new MockEnvironment()
                            .withProperty(
                                    "managed-agents.durable.jdbc-url",
                                    url
                                            + (url.contains("?") ? "&" : "?")
                                            + "currentSchema="
                                            + schema)
                            .withProperty("managed-agents.durable.initialize-schema", "true")
                            .withProperty("managed-agents.durable.jdbc-pool-max-size", "1")
                            .withProperty(
                                    "managed-agents.durable.jdbc-pool-acquire-timeout-ms", "250");
            var worker = Executors.newSingleThreadExecutor();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            try (var stores = new ManagedStores(env)) {
                var record = stores.records();
                var first =
                        worker.submit(
                                () ->
                                        record.transaction(
                                                "first",
                                                tx -> {
                                                    entered.countDown();
                                                    try {
                                                        assertTrue(
                                                                release.await(
                                                                        10, TimeUnit.SECONDS));
                                                    } catch (InterruptedException interrupted) {
                                                        Thread.currentThread().interrupt();
                                                        throw new IllegalStateException(
                                                                interrupted);
                                                    }
                                                    tx.put("", DurableJson.value("committed"));
                                                    return null;
                                                }));
                try {
                    assertTrue(entered.await(10, TimeUnit.SECONDS));
                    var failure =
                            assertThrows(
                                    DurableException.class,
                                    () -> record.transaction("other-scope", tx -> null));
                    assertEquals(DurableException.Code.UNAVAILABLE, failure.code());
                } finally {
                    release.countDown();
                }
                first.get(10, TimeUnit.SECONDS);
                String persisted = record.transaction("first", tx -> tx.get("").asText());
                assertEquals("committed", persisted);
            } finally {
                release.countDown();
                worker.shutdownNow();
                sql.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
