/*
 * Copyright 2025-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.checkpoint.savers.oracle;

import com.alibaba.cloud.ai.graph.checkpoint.savers.jdbc.JdbcCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.jdbc.JdbcCheckpointDialect;

import java.time.Duration;

import javax.sql.DataSource;

import io.micrometer.core.instrument.MeterRegistry;

/** Immutable checkpoint bodies and their retention leases for Oracle Database. */
public final class OracleCheckpointBlobStore extends JdbcCheckpointBlobStore {

	public OracleCheckpointBlobStore(DataSource dataSource, String namespace) {
		super(dataSource, namespace, JdbcCheckpointDialect.ORACLE);
	}

	public OracleCheckpointBlobStore(DataSource dataSource, String namespace, MeterRegistry meters,
			Duration snapshotLifetime) {
		super(dataSource, namespace, meters, snapshotLifetime, JdbcCheckpointDialect.ORACLE);
	}

}
