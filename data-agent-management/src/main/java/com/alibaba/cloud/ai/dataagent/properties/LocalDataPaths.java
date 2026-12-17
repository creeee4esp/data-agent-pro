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
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** 只解析默认路径，不在绑定配置或关闭采集时创建目录。 */
public final class LocalDataPaths {

	private LocalDataPaths() {
	}

	public static Path root() {
		return root(System.getenv());
	}

	public static Path root(Map<String, String> env) {
		String override = env.get("DATA_AGENT_DATA_ROOT");
		if (override != null && !override.isBlank()) {
			return external(Path.of(override));
		}
		String base = env.get("LOCALAPPDATA");
		if (base == null || base.isBlank()) {
			base = env.get("XDG_DATA_HOME");
		}
		Path home = base == null || base.isBlank() ? Path.of(System.getProperty("user.home"), ".local", "share")
				: Path.of(base);
		return external(home.resolve("DataAgentProMax"));
	}

	static Path journal() {
		return journal(System.getenv(), Path.of(System.getProperty("user.home")));
	}

	static Path journal(Map<String, String> env, Path home) {
		Path legacy = home.resolve(".data-agent/runs");
		if (env.getOrDefault("DATA_AGENT_DATA_ROOT", "").isBlank() && Files.isDirectory(legacy)) {
			return external(legacy);
		}
		return root(env).resolve("run-recording/journal");
	}

	private static Path external(Path path) {
		if (!path.isAbsolute()) {
			throw new IllegalArgumentException("DATA_AGENT_DATA_ROOT must be absolute");
		}
		Path normalized = path.normalize();
		Path existing = normalized;
		while (existing != null && Files.notExists(existing)) {
			existing = existing.getParent();
		}
		if (existing == null) {
			throw new IllegalArgumentException("Unreachable local data volume");
		}
		try {
			for (Path dir = existing.toRealPath(); dir != null; dir = dir.getParent()) {
				if (Files.exists(dir.resolve(".git"))) {
					throw new IllegalArgumentException("Local data directory must be outside Git");
				}
			}
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
		return normalized;
	}

}
