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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.graph.advisors.SkillPromptAugmentAdvisor;
import com.alibaba.cloud.ai.graph.skills.SpringAiSkillAdvisor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;

import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.io.FileSystemResource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileSystemSkillRegistryDefaultsTest {

	@TempDir
	Path tempDir;

	@Test
	void keepsDefaultPathsWithoutScanningTheHostDirectories() {
		FileSystemSkillRegistry implicit = FileSystemSkillRegistry.builder().autoLoad(false).build();
		FileSystemSkillRegistry explicit = FileSystemSkillRegistry.builder().defaultsEnabled(true).autoLoad(false).build();

		for (FileSystemSkillRegistry registry : List.of(implicit, explicit)) {
			assertEquals(Path.of(System.getProperty("user.home"), "saa", "skills"),
					Path.of(registry.getUserSkillsDirectory()));
			assertEquals(Path.of("skills").toAbsolutePath(), Path.of(registry.getProjectSkillsDirectory()));
		}
	}

	@Test
	void keepsTheOtherDefaultWhenOnlyOnePathIsConfigured() {
		FileSystemSkillRegistry user = FileSystemSkillRegistry.builder()
				.userSkillsDirectory(tempDir.toString()).autoLoad(false).build();
		FileSystemSkillRegistry project = FileSystemSkillRegistry.builder()
				.projectSkillsDirectory(tempDir.toString()).autoLoad(false).build();

		assertEquals(Path.of("skills").toAbsolutePath(), Path.of(user.getProjectSkillsDirectory()));
		assertEquals(Path.of(System.getProperty("user.home"), "saa", "skills"),
				Path.of(project.getUserSkillsDirectory()));
	}

	@Test
	void loadsOnlyTheExplicitDirectoryAcrossReloads() throws IOException {
		Path user = tempDir.resolve("user");
		Path project = tempDir.resolve("project");
		writeSkill(user, "shared");
		writeSkill(project, "purchase");

		FileSystemSkillRegistry shared = FileSystemSkillRegistry.builder()
				.defaultsEnabled(false)
				.userSkillsDirectory(new FileSystemResource(user))
				.build();
		FileSystemSkillRegistry purchase = FileSystemSkillRegistry.builder()
				.projectSkillsDirectory(project.toString())
				.defaultsEnabled(false)
				.build();

		assertNull(shared.getProjectSkillsDirectory());
		assertNull(purchase.getUserSkillsDirectory());
		assertTrue(shared.contains("shared"));
		assertTrue(purchase.contains("purchase"));

		String sharedInstructions = shared.getSkillLoadInstructions();
		assertTrue(sharedInstructions.contains(user.toString()));
		assertFalse(sharedInstructions.contains("Project Skills"));
		String purchaseInstructions = purchase.getSkillLoadInstructions();
		assertTrue(purchaseInstructions.contains(project.toString()));
		assertFalse(purchaseInstructions.contains("User Skills"));

		writeSkill(project, "order");
		shared.reload();
		purchase.reload();
		assertEquals(1, shared.size());
		assertEquals(2, purchase.size());
		assertFalse(shared.contains("order"));
		assertTrue(purchase.contains("order"));
	}

	@Test
	void preservesDeferredLoadingAndProjectPrecedence() throws IOException {
		Path user = tempDir.resolve("user");
		Path project = tempDir.resolve("project");
		writeSkill(user, "common");
		writeSkill(user, "shared");
		writeSkill(project, "common");

		FileSystemSkillRegistry registry = FileSystemSkillRegistry.builder()
				.defaultsEnabled(false)
				.userSkillsDirectory(user.toString())
				.projectSkillsDirectory(new FileSystemResource(project))
				.autoLoad(false)
				.build();

		assertEquals(0, registry.size());
		registry.reload();
		assertEquals(2, registry.size());
		assertEquals("project", registry.get("common").orElseThrow().getSource());
		assertEquals("user", registry.get("shared").orElseThrow().getSource());
	}

	@ParameterizedTest
	@NullAndEmptySource
	void remainsEmptyWithoutDirectoriesEvenWhenAdvisorsReload(String path) {
		FileSystemSkillRegistry registry = FileSystemSkillRegistry.builder()
				.defaultsEnabled(false)
				.userSkillsDirectory(path)
				.build();

		assertNull(registry.getUserSkillsDirectory());
		assertNull(registry.getProjectSkillsDirectory());
		assertEquals(0, registry.size());
		registry.reload();
		assertEquals(0, registry.size());
		assertFalse(registry.getSkillLoadInstructions().contains("Skill Locations"));

		ChatClientRequest request = new ChatClientRequest(new Prompt("Hello"), Map.of());
		SpringAiSkillAdvisor advisor = SpringAiSkillAdvisor.builder().skillRegistry(registry).autoReload(true).build();
		SkillPromptAugmentAdvisor augment = SkillPromptAugmentAdvisor.builder().skillRegistry(registry).build();
		assertSame(request, advisor.before(request, null));
		assertSame(request, augment.before(request, null));
	}

	private void writeSkill(Path root, String name) throws IOException {
		Path directory = Files.createDirectories(root.resolve(name));
		Files.writeString(directory.resolve("SKILL.md"), """
				---
				name: %s
				description: Test skill
				---
				# Test skill
				""".formatted(name));
	}

}
