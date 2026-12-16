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

import com.aliyun.oss.OSSClientBuilder;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.durable.jdbc.FileObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.extensions.durable.objects.OssObjectStore;
import io.agentscope.extensions.durable.objects.S3ObjectStore;
import io.minio.MinioClient;
import java.nio.file.Path;
import org.springframework.core.env.Environment;

/** Deployment assembly only. Store transactions and immutable object formats belong to Durable. */
public final class ManagedStores implements AutoCloseable {
    private final RecordStore records;
    private final ObjectStore objects;
    private final Runnable release;
    private final HikariDataSource pool;

    public ManagedStores(Environment env) {
        String url = env.getRequiredProperty("managed-agents.durable.jdbc-url");
        if (url.startsWith("jdbc:sqlite:")) {
            pool = null;
            records = JdbcRecordStore.sqlite(Path.of(url.substring("jdbc:sqlite:".length())));
        } else {
            if (!url.startsWith("jdbc:postgresql:"))
                throw new IllegalArgumentException("Durable requires SQLite or PostgreSQL");
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(url);
            config.setUsername(env.getProperty("managed-agents.durable.jdbc-user", "postgres"));
            config.setPassword(env.getProperty("managed-agents.durable.jdbc-password", ""));
            config.setMaximumPoolSize(
                    env.getProperty("managed-agents.durable.jdbc-pool-max-size", Integer.class, 8));
            config.setMinimumIdle(0);
            long acquireTimeoutMs =
                    env.getProperty(
                            "managed-agents.durable.jdbc-pool-acquire-timeout-ms",
                            Long.class,
                            15000L);
            if (acquireTimeoutMs < 250)
                throw new IllegalArgumentException(
                        "Durable JDBC acquisition timeout must be at least 250 ms");
            config.setConnectionTimeout(acquireTimeoutMs);
            int socketTimeout =
                    env.getProperty(
                            "managed-agents.durable.jdbc-socket-timeout-seconds",
                            Integer.class,
                            10);
            int idleTransactionTimeout =
                    env.getProperty(
                            "managed-agents.durable.jdbc-idle-transaction-timeout-seconds",
                            Integer.class,
                            10);
            if (socketTimeout < 0 || idleTransactionTimeout < 0)
                throw new IllegalArgumentException("Durable JDBC timeouts cannot be negative");
            config.addDataSourceProperty("socketTimeout", socketTimeout);
            config.setConnectionInitSql(
                    "SET idle_in_transaction_session_timeout = '" + idleTransactionTimeout + "s'");
            // The store's schema check already verifies connectivity with the acquisition timeout.
            config.setInitializationFailTimeout(-1);
            pool = new HikariDataSource(config);
            try {
                records =
                        new JdbcRecordStore(
                                pool::getConnection,
                                JdbcRecordStore.Dialect.POSTGRESQL,
                                env.getProperty(
                                        "managed-agents.durable.initialize-schema",
                                        Boolean.class,
                                        false));
            } catch (RuntimeException | Error failure) {
                pool.close();
                throw failure;
            }
        }
        try {
            var objectResources = objects(env, records);
            objects = objectResources.store();
            release = objectResources.release();
        } catch (RuntimeException | Error failure) {
            closeDatabase();
            throw failure;
        }
    }

    private record ObjectResources(ObjectStore store, Runnable release) {}

    private static ObjectResources objects(Environment env, RecordStore records) {
        String kind = env.getProperty("managed-agents.durable.objects", "database");
        String prefix = "managed-agents.durable.object-";
        return switch (kind) {
            case "database" -> new ObjectResources(new RecordObjectStore(records), () -> {});
            case "file" ->
                    new ObjectResources(
                            new FileObjectStore(
                                    Path.of(env.getRequiredProperty(prefix + "directory"))),
                            () -> {});
            case "s3" -> {
                var client =
                        MinioClient.builder()
                                .endpoint(env.getRequiredProperty(prefix + "endpoint"))
                                .credentials(
                                        env.getRequiredProperty(prefix + "access-key"),
                                        env.getRequiredProperty(prefix + "secret-key"))
                                .build();
                yield new ObjectResources(
                        new S3ObjectStore(
                                "managed-s3", env.getRequiredProperty(prefix + "bucket"), client),
                        () -> {});
            }
            case "oss" -> {
                String bucket = env.getRequiredProperty(prefix + "bucket");
                var client =
                        new OSSClientBuilder()
                                .build(
                                        env.getRequiredProperty(prefix + "endpoint"),
                                        env.getRequiredProperty(prefix + "access-key"),
                                        env.getRequiredProperty(prefix + "secret-key"));
                yield new ObjectResources(
                        new OssObjectStore("managed-oss", bucket, client), client::shutdown);
            }
            default -> throw new IllegalArgumentException("Unknown Durable object backend");
        };
    }

    public RecordStore records() {
        return records;
    }

    public ObjectStore objects() {
        return objects;
    }

    public void close() {
        try {
            release.run();
        } finally {
            closeDatabase();
        }
    }

    private void closeDatabase() {
        try {
            records.close();
        } finally {
            if (pool != null) pool.close();
        }
    }
}
