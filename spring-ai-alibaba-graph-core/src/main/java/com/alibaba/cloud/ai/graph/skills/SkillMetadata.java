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
package com.alibaba.cloud.ai.graph.skills;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Metadata for a Claude-style Skill.
 *
 * A Skill is a reusable package of instructions and context that extends the LLM's capabilities.
 * Skills are automatically discovered and used by the LLM when relevant to the user's request.
 */
public class SkillMetadata {

	private String name;

	private String description;

	private String skillPath;

	private String source;

	private String fullContent;

	private List<String> allowedTools = List.of();

	public SkillMetadata() {
	}

	public static Builder builder() {
		return new Builder();
	}

	public String getName() {
		return name;
	}

	public void setName(String name) {
		this.name = name;
	}

	public String getDescription() {
		return description;
	}

	public void setDescription(String description) {
		this.description = description;
	}

	public String getSkillPath() {
		return skillPath;
	}

	public void setSkillPath(String skillPath) {
		this.skillPath = skillPath;
	}

	public String getSource() {
		return source;
	}

	public void setSource(String source) {
		this.source = source;
	}

	public String getFullContent() {
		return fullContent;
	}

	public List<String> getAllowedTools() {
		return allowedTools;
	}

	public void setAllowedTools(List<String> allowedTools) {
		this.allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
	}

	public String loadFullContent() throws IOException {
		if (fullContent == null) {
			Path skillFile = Path.of(skillPath, "SKILL.md");
			if (!Files.exists(skillFile)) {
				throw new IOException("SKILL.md not found at: " + skillFile);
			}

			String rawContent = Files.readString(skillFile);
			fullContent = removeFrontmatter(rawContent);
		}
		return fullContent;
	}

	private String removeFrontmatter(String content) {
		if (!content.startsWith("---")) {
			return content;
		}

		int endIndex = closingDelimiterIndex(content);
		if (endIndex == -1) {
			return content;
		}

		return bodyAfterDelimiter(content, endIndex);
	}

	/**
	 * Finds the frontmatter closing delimiter. Only a line that contains nothing but
	 * {@code ---} closes the frontmatter, so dashes inside a value stay part of it.
	 * LF, CRLF and CR-only line endings are all recognized.
	 * @return index where the closing delimiter line starts, or -1 if there is none
	 */
	private static int closingDelimiterIndex(String content) {
		int lineEnd = nextLineBreak(content, 3);
		while (lineEnd != -1) {
			int lineStart = skipLineBreak(content, lineEnd);
			int nextLineEnd = nextLineBreak(content, lineStart);
			String line = (nextLineEnd == -1) ? content.substring(lineStart)
					: content.substring(lineStart, nextLineEnd);
			if (line.stripTrailing().equals("---")) {
				return lineStart;
			}
			lineEnd = nextLineEnd;
		}
		return -1;
	}

	private static String bodyAfterDelimiter(String content, int delimiterIndex) {
		int lineEnd = nextLineBreak(content, delimiterIndex);
		return (lineEnd == -1) ? "" : content.substring(skipLineBreak(content, lineEnd)).trim();
	}

	private static int nextLineBreak(String content, int fromIndex) {
		int lf = content.indexOf('\n', fromIndex);
		int cr = content.indexOf('\r', fromIndex);
		if (lf == -1) {
			return cr;
		}
		return (cr == -1) ? lf : Math.min(lf, cr);
	}

	private static int skipLineBreak(String content, int lineBreakIndex) {
		if (content.charAt(lineBreakIndex) == '\r' && lineBreakIndex + 1 < content.length()
				&& content.charAt(lineBreakIndex + 1) == '\n') {
			return lineBreakIndex + 2;
		}
		return lineBreakIndex + 1;
	}


	@Override
	public String toString() {
		return "SkillMetadata{" +
				"name='" + name + '\'' +
				", description='" + description + '\'' +
				", skillPath='" + skillPath + '\'' +
				", source='" + source + '\'' +
				", allowedTools=" + allowedTools +
				'}';
	}

	public static class Builder {
		private final SkillMetadata metadata = new SkillMetadata();

		public Builder name(String name) {
			metadata.name = name;
			return this;
		}

		public Builder description(String description) {
			metadata.description = description;
			return this;
		}

		public Builder skillPath(String skillPath) {
			metadata.skillPath = skillPath;
			return this;
		}

		public Builder source(String source) {
			metadata.source = source;
			return this;
		}

		public Builder fullContent(String fullContent) {
			metadata.fullContent = fullContent;
			return this;
		}

		public Builder allowedTools(List<String> allowedTools) {
			metadata.allowedTools = allowedTools == null ? List.of() : List.copyOf(allowedTools);
			return this;
		}

		public SkillMetadata build() {
			if (metadata.name == null || metadata.name.isEmpty()) {
				throw new IllegalStateException("Skill name is required");
			}
			if (metadata.description == null || metadata.description.isEmpty()) {
				throw new IllegalStateException("Skill description is required");
			}
			if (metadata.skillPath == null || metadata.skillPath.isEmpty()) {
				throw new IllegalStateException("Skill path is required");
			}
			if (metadata.allowedTools == null) {
				metadata.allowedTools = List.of();
			}
			return metadata;
		}
	}
}
