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
package com.alibaba.cloud.ai.graph.skills.registry.filesystem;

import java.nio.file.Files;
import java.nio.file.Path;

import com.alibaba.cloud.ai.graph.skills.SkillMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class SkillScannerFrontmatterTest {

	@TempDir
	Path tempDir;

	@Test
	void descriptionContainingDashesStillLoads() throws Exception {
		Path skillDir = writeSkill("separator-helper", """
				---
				name: separator-helper
				description: "Use --- to separate sections"
				---

				Body text.
				""");

		SkillMetadata metadata = new SkillScanner().loadSkill(skillDir);

		assertNotNull(metadata);
		assertEquals("Use --- to separate sections", metadata.getDescription());
		assertEquals("Body text.", metadata.getFullContent());
	}

	@Test
	void lazyContentLoadingKeepsDashesInDescriptionAndBody() throws Exception {
		Path skillDir = writeSkill("separator-helper", """
				---
				name: separator-helper
				description: "Use --- to separate sections"
				---

				First part.

				---

				Second part.
				""");

		SkillMetadata metadata = SkillMetadata.builder()
			.name("separator-helper")
			.description("Use --- to separate sections")
			.skillPath(skillDir.toString())
			.build();

		assertEquals("First part.\n\n---\n\nSecond part.", metadata.loadFullContent());
	}

	@Test
	void crlfFrontmatterStillLoads() throws Exception {
		Path skillDir = writeSkill("crlf-helper",
				"---\r\nname: crlf-helper\r\ndescription: \"Use --- here\"\r\n---\r\n\r\nBody text.\r\n");

		SkillMetadata metadata = new SkillScanner().loadSkill(skillDir);

		assertNotNull(metadata);
		assertEquals("Use --- here", metadata.getDescription());
		assertEquals("Body text.", metadata.getFullContent());
	}

	@Test
	void crOnlyFrontmatterStillLoads() throws Exception {
		Path skillDir = writeSkill("cr-helper",
				"---\rname: cr-helper\rdescription: \"Use --- here\"\r---\r\rBody text.\r");

		SkillMetadata metadata = new SkillScanner().loadSkill(skillDir);

		assertNotNull(metadata);
		assertEquals("Use --- here", metadata.getDescription());
		assertEquals("Body text.", metadata.getFullContent());
	}

	@Test
	void missingClosingDelimiterDoesNotLoad() throws Exception {
		Path skillDir = writeSkill("unclosed-helper", """
				---
				name: unclosed-helper
				description: "Use --- to separate sections"

				Body text.
				""");

		assertNull(new SkillScanner().loadSkill(skillDir));
	}

	private Path writeSkill(String name, String content) throws Exception {
		Path skillDir = Files.createDirectories(tempDir.resolve(name));
		Files.writeString(skillDir.resolve("SKILL.md"), content);
		return skillDir;
	}

}
