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
package com.alibaba.cloud.ai.graph.agent.extension.tools.filesystem;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.function.FunctionToolCallback;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.Paths;
import java.util.stream.Stream;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Predicate;

/**
 * Tool for finding files matching a glob pattern.
 */
public class GlobTool implements BiFunction<String, ToolContext, String> {

	public static final String DESCRIPTION = """
			Find files matching a glob pattern.
			
			Usage:
			- Supports standard glob patterns: `*` (any characters), `**` (any directories), `?` (single character)
			- Returns a list of absolute file paths that match the pattern
			
			Examples:
			- `**/*.java` - Find all Java files
			- `*.txt` - Find all text files in root
			- `/src/**/*.xml` - Find all XML files under /src
			""";

	public GlobTool() {
	}

	@Override
	public String apply(
			@ToolParam(description = "The glob pattern to match files") String pattern,
			ToolContext toolContext) {
		return apply(pattern, Paths.get(System.getProperty("user.dir")));
	}

	/**
	 * Visible for tests, so that a scratch directory can stand in for the working
	 * directory.
	 */
	String apply(String pattern, Path basePathObj) {
		try {
			PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pattern);
			// The documented form '/src/**/*.xml' means "under src of the working
			// directory". Compile the pattern without the leading separator so it can also
			// be matched against paths relative to the working directory.
			PathMatcher rootedMatcher = pattern.length() > 1 && pattern.startsWith("/")
					? FileSystems.getDefault().getPathMatcher("glob:" + pattern.substring(1)) : null;

			List<String> matchedFiles = collect(basePathObj,
					path -> matcher.matches(basePathObj.relativize(path)) || matcher.matches(path));
			// A pattern that already matched as an absolute path keeps exactly that
			// meaning; reading it a second way would widen an existing result set. Only a
			// pattern that matched nothing that way is read relative to the working
			// directory.
			if (matchedFiles.isEmpty() && rootedMatcher != null) {
				PathMatcher relativeMatcher = rootedMatcher;
				matchedFiles = collect(basePathObj, path -> relativeMatcher.matches(basePathObj.relativize(path)));
			}

			if (matchedFiles.isEmpty()) {
				return "No files found matching pattern: " + pattern;
			}

			return String.join("\n", matchedFiles);
		}
		catch (IOException e) {
			return "Error searching for files: " + e.getMessage();
		}
	}

	private static List<String> collect(Path basePathObj, Predicate<Path> filter) throws IOException {
		List<String> matchedFiles = new ArrayList<>();
		try (Stream<Path> paths = Files.walk(basePathObj)) {
			paths.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
					.filter(filter)
					.forEach(path -> matchedFiles.add(path.toString()));
		}
		return matchedFiles;
	}

	public static ToolCallback createGlobToolCallback(String description) {
		var tool = new GlobTool();
		return FunctionToolCallback.builder("glob", (Input input, ToolContext context) ->
				tool.apply(input.pattern(), context)).description(description).inputType(Input.class).build();
	}
	private record Input(@ToolParam(description = "The glob pattern to match files") String pattern) {
	}

}
