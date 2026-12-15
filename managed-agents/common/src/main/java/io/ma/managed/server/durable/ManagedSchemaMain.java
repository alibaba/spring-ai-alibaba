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

import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.sql.DriverManager;

/** Explicit deployment job; normal service startup validates existing Durable tables. */
public final class ManagedSchemaMain {
    private ManagedSchemaMain() {}

    public static void main(String[] args) {
        String url = required("MANAGED_DURABLE_JDBC_URL");
        if (!url.startsWith("jdbc:postgresql:"))
            throw new IllegalArgumentException("Schema job requires PostgreSQL");
        String user = required("MANAGED_DURABLE_JDBC_USER");
        String password = required("MANAGED_DURABLE_JDBC_PASSWORD");
        try (var store =
                new JdbcRecordStore(
                        () -> DriverManager.getConnection(url, user, password),
                        JdbcRecordStore.Dialect.POSTGRESQL,
                        true)) {
            store.capabilities();
        }
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank())
            throw new IllegalArgumentException("Required: " + key);
        return value;
    }
}
