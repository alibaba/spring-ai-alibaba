/*
 * Copyright 2024-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.checkpoint;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Calls the unmodified 2.1.0.0 saver from a separate Graph Core class loader. */
public final class PublishedCheckpointSaver implements AutoCloseable {

	private static final String PACKAGE = "com.alibaba.cloud.ai.graph.";

	private static final String PUBLISHED_JAR = "com/alibaba/cloud/ai/spring-ai-alibaba-graph-core/2.1.0.0/spring-ai-alibaba-graph-core-2.1.0.0.jar";

	private static final String RELEASE_SHA256 = "281da987a36274592f26af9927b933fd264bb0cff6bce6966e5439abc9dae389";

	private final URLClassLoader loader;

	private final Class<?> configClass;

	private final Class<?> checkpointClass;

	public PublishedCheckpointSaver() throws Exception {
		String localRepo = System.getProperty("maven.repo.local",
				Path.of(System.getProperty("user.home"), ".m2", "repository").toString());
		Path cache = Path.of(localRepo).resolve(PUBLISHED_JAR);
		String configured = System.getProperty("checkpoint.bridge.publishedJar",
				System.getenv("CHECKPOINT_BRIDGE_PUBLISHED_JAR"));
		Path artifact = configured == null ? cache : Path.of(configured);
		assumeTrue(configured != null || Files.isRegularFile(artifact),
				() -> "Published Graph Core jar missing: " + artifact);
		String hash = HexFormat.of()
			.formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(artifact)));
		if (configured == null) {
			assumeTrue(RELEASE_SHA256.equals(hash),
					"Local Maven cache does not contain the original Graph Core release");
		}
		assertEquals(RELEASE_SHA256, hash, "The compatibility fixture must be the original released jar");
		loader = new URLClassLoader(new URL[] { artifact.toUri().toURL() }, getClass().getClassLoader()) {
			@Override
			protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
				if (!name.startsWith(PACKAGE)) {
					return super.loadClass(name, resolve);
				}
				synchronized (getClassLoadingLock(name)) {
					Class<?> loaded = findLoadedClass(name);
					if (loaded == null) {
						loaded = findClass(name);
					}
					if (resolve) {
						resolveClass(loaded);
					}
					return loaded;
				}
			}
		};
		configClass = loader.loadClass(PACKAGE + "RunnableConfig");
		checkpointClass = loader.loadClass(PACKAGE + "checkpoint.Checkpoint");
	}

	public Object builder(String saver) throws Exception {
		return loader.loadClass(PACKAGE + "checkpoint.savers." + saver).getMethod("builder").invoke(null);
	}

	public void configure(Object builder, String setter, Class<?> type, Object value) throws Exception {
		builder.getClass().getMethod(setter, type).invoke(builder, value);
	}

	public void createOption(Object builder, String saverPackage, String value) throws Exception {
		var option = loader.loadClass(PACKAGE + "checkpoint.savers." + saverPackage + ".CreateOption");
		configure(builder, "createOption", option, option.getField(value).get(null));
	}

	public Object build(Object builder) throws Exception {
		return invoke(builder, "build", new Class<?>[0]);
	}

	public void write(Object saver, String thread, Map<String, Object> state) throws Exception {
		Object builder = checkpointClass.getMethod("builder").invoke(null);
		configure(builder, "nodeId", String.class, "prepare");
		configure(builder, "nextNodeId", String.class, "finish");
		configure(builder, "state", Map.class, state);
		invoke(saver, "put", new Class<?>[] { configClass, checkpointClass }, config(thread),
				invoke(builder, "build", new Class<?>[0]));
	}

	public Object read(Object saver, String thread, String key) throws Exception {
		var checkpoint = (Optional<?>) invoke(saver, "get", new Class<?>[] { configClass }, config(thread));
		if (checkpoint.isEmpty()) {
			return null;
		}
		return ((Map<?, ?>) invoke(checkpoint.get(), "getState", new Class<?>[0])).get(key);
	}

	private Object config(String thread) throws Exception {
		var builder = configClass.getMethod("builder").invoke(null);
		configure(builder, "threadId", String.class, thread);
		return invoke(builder, "build", new Class<?>[0]);
	}

	private static Object invoke(Object target, String method, Class<?>[] signature, Object... args) throws Exception {
		try {
			return target.getClass().getMethod(method, signature).invoke(target, args);
		}
		catch (InvocationTargetException ex) {
			if (ex.getCause() instanceof Exception cause) {
				throw cause;
			}
			throw ex;
		}
	}

	@Override
	public void close() throws IOException {
		loader.close();
	}

}
