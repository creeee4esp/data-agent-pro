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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class RunArchiveTest {

	@TempDir
	Path dir;

	DataAgentProperties config() {
		var props = new DataAgentProperties();
		var r = props.getRunRecording();
		r.setEnabled(true);
		r.setManaged(true);
		r.setDirectory(dir.toString());
		return props;
	}

	// 第二个写入者被拒绝时不能继续挂接模型包装，否则空执行段会破坏业务。
	@Test
	void archiveHeaderCannotBePersisted() throws IOException {
		var id = RunJournal.runId("h");
		try (var journal = new RunJournal(config())) {
			var store = journal.store();
			var ref = store.save(id,
					Map.of("X-Archive-Key", "synthetic-value", "question", "X-Archive-Key: synthetic-value"));
			assertEquals(RunStore.Capture.REDACTED, ref.status());
			assertFalse(new String(store.load(id, ref)).contains("synthetic-value"));
		}
	}

	@Test
	void refusedWriterDoesNotEnableInteractionWrapping() throws IOException {
		var p = config();
		p.getRunRecording().setInteractionsEnabled(true);
		try (var owner = new RunJournal(p); var other = new RunJournal(p)) {
			assertTrue(owner.interactionsEnabled());
			assertFalse(other.enabled());
			assertFalse(other.interactionsEnabled());
		}
	}

	@Test
	void archiveExpiredRunWithoutOverwritingSource() throws IOException {
		var p = config();
		var id = RunJournal.runId("retained");
		p.getRunRecording().setDirectory(dir.resolve("live").toString());
		try (var journal = new RunJournal(p)) {
			var files = (FileRunStore) journal.store();
			var start = java.time.Instant.EPOCH;
			var execution = UUID.randomUUID();
			UUID parent = null;
			long seq = 0;
			for (String type : java.util.List.of("RUN_CREATED", "RUN_STARTED", "EXECUTION_STARTED",
					"EXECUTION_ENDED")) {
				boolean done = type.equals("EXECUTION_ENDED");
				var e = new RunStore.Event(id, execution, null, UUID.randomUUID(), parent, ++seq, type,
						done ? RunStore.Status.COMPLETED : RunStore.Status.RUNNING, "graph", start, done ? start : null,
						done ? 0L : null, null,
						type.equals("EXECUTION_STARTED") ? files.save(id, Map.of("version", 2)) : null,
						done ? files.save(id, "answer") : null, null, null, false, null);
				files.append(e);
				parent = e.eventId();
			}
			var root = Files.createDirectory(dir.resolve("cold"));
			var management = new ArchiveMaintenance(files, p.getRunRecording());
			management.archive(id, root);
			assertEquals(files.read(id), new FileRunStore(root).read(id));
			assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> management.archive(id, root));
			assertThrows(IOException.class, () -> ArchiveMaintenance.retire(p.getRunRecording(), id, root));
		}
		ArchiveMaintenance.retire(p.getRunRecording(), id, dir.resolve("cold"));
		assertTrue(new FileRunStore(dir.resolve("live")).runs().isEmpty());
		assertEquals(new FileRunStore(dir.resolve("cold")).read(id),
				new FileRunStore(dir.resolve("live/.retired")).read(id));
	}

	@Test
	void offlineCopyAndPreview() throws IOException {
		var p = config();
		var id = RunJournal.runId("copy");
		try (var journal = new RunJournal(p)) {
			journal.start("copy", false, "agent", null, "q", "1", "s")
				.finish(RunStore.Status.COMPLETED, null, "answer");
			var maintenance = new ArchiveMaintenance((FileRunStore) journal.store(), p.getRunRecording());
			assertTrue(maintenance.preview(java.time.Instant.now()).eligible().isEmpty());
			assertEquals(java.util.List.of(id),
					maintenance.preview(java.time.Instant.now().plusSeconds(10000000)).eligible());
			assertThrows(IllegalArgumentException.class, () -> maintenance.archive(id, dir));
		}
	}

	@Test
	void writeFailureSurvivesRestart() throws IOException {
		var p = config();
		var id = RunJournal.runId("partial");
		try (var journal = new RunJournal(p)) {
			var execution = journal.start("partial", false, "agent", null, "q", "1", "s");
			var files = (FileRunStore) journal.store();
			Files.createFile(files.directory(id).resolve("00000000000000000004.event"));
			execution.finish(RunStore.Status.COMPLETED, null, "answer");
		}
		assertTrue(new FileRunStore(dir).read(id).issues().contains("WRITE_FAILURE"));
	}

	@Test
	void writerAndReplay() throws IOException {
		try (var journal = new RunJournal(config())) {
			assertThrows(IOException.class, () -> FileRunStore.managed(dir));
			var e = journal.start("r", false, "graph", null, "question", "1", "s");
			var id = RunJournal.runId("r");
			var store = journal.store();
			var first = store.read(id).events().get(0);
			store.append(first);
			assertEquals(3, store.read(id).events().size());
			assertThrows(IOException.class, () -> new FileRunStore(dir).append(first));
			for (long seq : new long[] { 4, 6 }) {
				var next = new RunStore.Event(id, first.executionId(), null,
						seq == 4 ? first.eventId() : UUID.randomUUID(), null, seq, first.type(), first.status(),
						"graph", first.startTime(), null, null, null, null, null, null, null, false, null);
				assertThrows(IOException.class, () -> store.append(next));
			}
			e.finish(RunStore.Status.COMPLETED, null, "answer");
			assertEquals(java.util.List.of(), store.read(id).issues());
			Files.writeString(dir.resolve(id.toString()).resolve("00000000000000000003.event"), "{}");
			assertTrue(store.read(id).issues().stream().anyMatch(i -> i.startsWith("INVALID_EVENT")));
		}
		try (var reopened = FileRunStore.managed(dir)) {
			assertEquals(java.util.List.of(RunJournal.runId("r")), reopened.runs());
		}
	}

	@Test
	void metadataAndCredentials() throws IOException {
		try (var journal = new RunJournal(config());
				var scope = new RunProfile("test", "b", "q", "v", "db", "1").open()) {
			var run = journal.start("r", false, "graph", null,
					Map.of("signature", "hide", "message", "session_key=hide"), "1", "s");
			run.finish(RunStore.Status.COMPLETED, null, "answer");
			var id = RunJournal.runId("r");
			var store = journal.store();
			var events = store.read(id).events();
			assertFalse(new String(store.load(id, events.get(1).input())).contains("hide"));
			assertTrue(new String(store.load(id, events.get(2).input())).contains("\"experiment\":\"test\""));
		}
	}

}
