/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.dataagent.properties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LocalDataPathsTest {

	@Test
	void defaultsAndExplicitPaths(@TempDir Path home) throws IOException {
		var env = Map.of("LOCALAPPDATA", home.toString());
		Path root = home.resolve("DataAgentProMax");
		assertEquals(root.resolve("run-recording/journal"), LocalDataPaths.journal(env, home));
		assertFalse(Files.exists(root));
		// 已有用户不分裂旧归档。显式指定新目录时才切换。
		Path old = Files.createDirectories(home.resolve(".data-agent/runs"));
		assertEquals(old, LocalDataPaths.journal(env, home));
		assertEquals(root.resolve("run-recording/journal"),
				LocalDataPaths.journal(Map.of("DATA_AGENT_DATA_ROOT", root.toString()), home));
		var properties = new DataAgentProperties();
		assertEquals(LocalDataPaths.journal().toString(), properties.getRunRecording().getDirectory());
		assertEquals(LocalDataPaths.root().resolve("vectorstore/vectorstore.json").toString(),
				properties.getVectorStore().getFilePath());
		assertEquals(LocalDataPaths.root().resolve("uploads"), new FileStorageProperties().getLocalBasePath());
	}

	@Test
	void rejectsRelativeAndNestedGitPaths(@TempDir Path repo) throws IOException {
		Files.createFile(repo.resolve(".git"));
		for (String value : new String[] { "relative", repo.resolve("missing/nested").toString() }) {
			assertThrows(IllegalArgumentException.class,
					() -> LocalDataPaths.root(Map.of("DATA_AGENT_DATA_ROOT", value)));
		}
	}

}
