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
package com.alibaba.cloud.ai.dataagent.service.run;

import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 运维入口，无 HTTP 路由。在线只做巡检，停写后才能复制完整归档。 */
public final class ArchiveMaintenance {

	public record Plan(long bytes, long free, boolean lowSpace, int orphanPayloads, List<UUID> inspect,
			List<UUID> eligible) {
	}

	private final FileRunStore files;

	private final DataAgentProperties.RunRecording config;

	public ArchiveMaintenance(FileRunStore files, DataAgentProperties.RunRecording config) {
		this.files = files;
		this.config = config;
	}

	public Plan preview(Instant at) throws IOException {
		if (config.getRetentionDays() < 1)
			throw new IllegalArgumentException();
		long free = Files.getFileStore(files.root()).getUsableSpace();
		int orphans = 0;
		long bytes = 0;
		var inspect = new ArrayList<UUID>();
		var eligible = new ArrayList<UUID>();
		for (UUID id : files.runs()) {
			var data = RunIndex.build(files, id, false);
			var s = data.summary();
			bytes += s.bytes();
			orphans += s.orphanPayloads();
			if (!"COMPLETE".equals(s.integrity()))
				inspect.add(id);
			else if (s.status() != RunStore.Status.WAITING_FOR_USER && data.events()
				.get(data.events().size() - 1)
				.endTime()
				.isBefore(at.minus(config.getRetentionDays(), ChronoUnit.DAYS)))
				eligible.add(id);
		}
		return new Plan(bytes, free, free < config.getMinFreeBytes(), orphans, List.copyOf(inspect),
				List.copyOf(eligible));
	}

	/** 离线整组退役。保留冷副本与原始目录，不暴露删除操作。 */
	public static void retire(DataAgentProperties.RunRecording config, UUID id, Path coldRoot) throws IOException {
		Path live = Path.of(config.getDirectory()).toRealPath();
		Path cold = coldRoot.toRealPath();
		if (cold.startsWith(live) || !Files.isRegularFile(live.resolve(".writer"), LinkOption.NOFOLLOW_LINKS))
			throw new IllegalArgumentException();
		try (var exclusive = FileRunStore.managed(live)) {
			if (!new ArchiveMaintenance(exclusive, config).preview(Instant.now()).eligible().contains(id))
				throw new IllegalArgumentException();
			var source = RunIndex.build(exclusive, id, false);
			var copy = RunIndex.build(new FileRunStore(cold), id, false);
			if (!source.equals(copy))
				throw new IOException("Verified cold copy required");
			Path retired = Files.createDirectories(live.resolve(".retired"));
			if (!retired.toRealPath().equals(retired) || Files.isSymbolicLink(retired))
				throw new IOException("Unsafe retirement path");
			Files.move(exclusive.directory(id), retired.resolve(id.toString()));
		}
	}

	public void archive(UUID id, Path destination) throws IOException {
		files.writable();
		if (!preview(Instant.now()).eligible().contains(id))
			throw new IllegalArgumentException();
		Path source = files.directory(id);
		Path root = destination.toRealPath();
		if (root.startsWith(files.root().toRealPath()))
			throw new IllegalArgumentException();
		if (Files.exists(root.resolve(id.toString()), LinkOption.NOFOLLOW_LINKS))
			throw new java.nio.file.FileAlreadyExistsException(id.toString());
		Path staged = Files.createTempDirectory(root, "pending-");
		Path copy = Files.createDirectory(staged.resolve(id.toString()));
		try (var contents = Files.list(source)) {
			for (Path path : contents.toList()) {
				String name = path.getFileName().toString();
				if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
						|| !name.matches("[0-9]{20}[.]event([.]sha256)?|[a-f0-9-]{36}[.]json|[.]v2"))
					throw new IOException("Unexpected archive entry");
				Files.copy(path, copy.resolve(name), LinkOption.NOFOLLOW_LINKS);
			}
		}
		var snapshot = RunIndex.build(new FileRunStore(staged), id, false);
		if (!snapshot.equals(RunIndex.build(files, id, false)))
			throw new IOException("Snapshot validation failed");
		Files.move(copy, root.resolve(id.toString()));
		Files.delete(staged);
	}

}
