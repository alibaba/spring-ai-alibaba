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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The builder documentation and the {@code SkillsAgentHook} examples configure the skills
 * directory as {@code ~/saa/skills}. {@link Path#of(String)} treats {@code ~} as a literal
 * directory name, so the documented value used to be kept verbatim and the directory was
 * never found.
 */
class FileSystemSkillRegistryTildeTest {

	@TempDir
	Path projectSkills;

	@Test
	void expandsTildeInUserSkillsDirectory() {
		FileSystemSkillRegistry registry = FileSystemSkillRegistry.builder()
				.userSkillsDirectory("~/saa/skills")
				.projectSkillsDirectory(projectSkills.toString())
				.build();

		assertEquals(Path.of(System.getProperty("user.home"), "saa", "skills").toString(),
				registry.getUserSkillsDirectory());
	}

	@Test
	void expandsTildeInProjectSkillsDirectory() {
		FileSystemSkillRegistry registry = FileSystemSkillRegistry.builder()
				.userSkillsDirectory(projectSkills.toString())
				.projectSkillsDirectory("~/saa/project-skills")
				.build();

		assertEquals(Path.of(System.getProperty("user.home"), "saa", "project-skills").toString(),
				registry.getProjectSkillsDirectory());
	}

}
