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
package com.alibaba.cloud.ai.graph.agent.tools.internal;

import java.nio.file.FileSystems;
import java.nio.file.PathMatcher;

/** Compiles the glob patterns that the file search tools accept. */
public final class GlobMatchers {

	private GlobMatchers() {
	}

	/**
	 * Compiles a glob in which a {@code **} path segment matches zero or more directories.
	 * The JDK matcher needs at least one, so its {@code **}{@code /pom.xml} misses a
	 * {@code pom.xml} directly under the search directory.
	 * @throws java.util.regex.PatternSyntaxException if the pattern is invalid
	 */
	public static PathMatcher compile(String pattern) {
		return FileSystems.getDefault().getPathMatcher("glob:" + makeRecursiveSegmentsOptional(pattern));
	}

	private static String makeRecursiveSegmentsOptional(String pattern) {
		StringBuilder glob = new StringBuilder(pattern.length() + 8);
		boolean inGroup = false;
		boolean inClass = false;
		for (int i = 0; i < pattern.length(); i++) {
			char c = pattern.charAt(i);
			// JDK globs cannot nest groups, so a segment inside {...} is left as it is.
			if (!inGroup && !inClass && pattern.startsWith("**/", i) && (i == 0 || pattern.charAt(i - 1) == '/')) {
				glob.append("{**/,}");
				i += 2;
				continue;
			}
			glob.append(c);
			if (c == '\\' && !inClass && i + 1 < pattern.length()) {
				glob.append(pattern.charAt(++i));
			}
			else if (inClass) {
				inClass = c != ']';
			}
			else if (c == '[') {
				inClass = true;
			}
			else if (c == '{') {
				inGroup = true;
			}
			else if (c == '}') {
				inGroup = false;
			}
		}
		return glob.toString();
	}

}
