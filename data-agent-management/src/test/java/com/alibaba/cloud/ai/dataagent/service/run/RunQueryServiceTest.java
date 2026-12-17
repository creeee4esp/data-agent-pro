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
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Interaction;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class RunQueryServiceTest {

	@TempDir
	Path dir;

	final UUID id = RunJournal.runId("r");

	final DataAgentProperties properties = new DataAgentProperties();

	RunJournal journal;

	RunQueryService service;

	@BeforeEach
	void setup() {
		var settings = properties.getRunRecording();
		settings.setEnabled(true);
		settings.setManaged(true);
		settings.setDirectory(dir.resolve("archive").toString());
		journal = new RunJournal(properties);
		service = new RunQueryService(journal);
	}

	@AfterEach
	void close() throws IOException {
		journal.close();
	}

	private void sample() {
		var run = journal.start("r", false, "agent", null, "question", "1", "s");
		var visit = run.enter("n", "Recall", Map.of("large", "x".repeat(50000)));
		var rec = journal.recorder(visit.context(Context.root()), "agent_runtime");
		for (String model : List.of("one", "two")) {
			UUID call = UUID.randomUUID();
			var base = new Interaction(2, call, null, 0, null, null, null, null, null, null);
			var start = rec.write("MODEL_CALL_STARTED", null, base, Status.RUNNING, Instant.EPOCH, null,
					Map.of("provider", "p", "source", "agent_runtime", "call_type", "CHAT"), null, null);
			for (int no = 1; no <= 2; no++) {
				var link = new Interaction(2, call, UUID.randomUUID(), no, null, null, null, null, null, null);
				var attempt = rec.write("MODEL_ATTEMPT_STARTED", start, link, Status.RUNNING, Instant.EPOCH, null,
						Map.of("request", Map.of("model", model, "temperature", 0)), null, null);
				var data = Map.of("usage_status", "provider_reported", "response_capture", "json", "response",
						Map.of("usage", Map.of("prompt_tokens", 10, "completion_tokens", 2, "total_tokens", 12,
								"prompt_cache_hit_tokens", 3)));
				rec.write(no == 1 ? "MODEL_ATTEMPT_FAILED" : "MODEL_ATTEMPT_COMPLETED", attempt, link,
						no == 1 ? Status.FAILED : Status.COMPLETED, Instant.EPOCH, no * 10L, null,
						no == 1 ? null : data, null);
			}
			rec.write("MODEL_CALL_COMPLETED", start, base, Status.COMPLETED, Instant.EPOCH, 30L, null, null, null);
		}
		visit.end(Status.COMPLETED, null, List.of("a"));
		run.finish(Status.COMPLETED, null, "answer");
	}

	// 发现外部损坏时，已建立的索引也应在按需读取失败后失效。
	@Test
	void distinctToolExecutionAndReceipts() throws IOException {
		var run = journal.start("r", false, "graph", null, "q", "1", "s");
		var visit = run.enter("x", "Agent", Map.of());
		var recorder = journal.recorder(visit.context(Context.root()), "agent_runtime");
		var tool = UUID.randomUUID();
		var link = new Interaction(2, null, null, 1, tool, UUID.randomUUID(), null, null, null, null);
		var p = recorder.write("TOOL_CALL_PROPOSED", null, link, Status.RUNNING, Instant.EPOCH, null,
				Map.of("tool_name", "describe"), null, null);
		var start = recorder.write("TOOL_EXECUTION_STARTED", p, link, Status.RUNNING, Instant.EPOCH, null, Map.of(),
				null, null);
		var end = recorder.write("TOOL_EXECUTION_COMPLETED", start, link, Status.COMPLETED, Instant.EPOCH, 13L, null,
				"result", null);
		for (int i = 0; i < 2; i++) {
			var delivery = new Interaction(2, null, UUID.randomUUID(), 1, tool, link.toolExecutionId(),
					UUID.randomUUID(), null, null, "unchanged");
			var sent = recorder.write("TOOL_RESULT_DELIVERY_STARTED", end, delivery, Status.RUNNING, Instant.EPOCH,
					null, "result", null, null);
			recorder.write("TOOL_RESULT_DELIVERY_COMPLETED", sent, delivery, Status.COMPLETED, Instant.EPOCH, 17L, null,
					null, null);
		}
		visit.end(Status.COMPLETED, null, Map.of());
		run.finish(Status.COMPLETED, null, "ok");
		var group = service.statistics("tool", Map.of("tool", "describe")).get(0);
		assertEquals(1, group.proposals());
		assertEquals(1, group.executions());
		assertEquals(2, group.delivered());
		assertEquals(13L, group.p95Ns());
		assertEquals(2, service.rows("delivery", Map.of("toolId", tool.toString())).size());
	}

	@Test
	void missingCompletedNodeOutputCannotBeComplete() throws IOException {
		var run = journal.start("r", false, "graph", null, "q", "1", "s");
		run.enter("n", "n", Map.of()).end(Status.COMPLETED, null, null);
		run.finish(Status.COMPLETED, null, "answer");
		assertEquals("INCOMPLETE", service.summary(id).integrity());
	}

	@Test
	void resumeAcrossSessionsKeepsHistory() throws IOException {
		journal.start("r", false, "graph", null, "q", "1", "s").finish(Status.WAITING_FOR_USER, null, null);
		assertEquals(Status.WAITING_FOR_USER, service.summary(id).status());
		journal.start("r", true, "graph", null, "resume", "1", "different").finish(Status.COMPLETED, null, "answer");
		assertEquals(Status.COMPLETED, service.summary(id).status());
		assertEquals(2,
				service.tree(id).events().stream().filter(e -> e.type().equals("EXECUTION_STARTED")).count());
	}

	@Test
	void corruptBodyInvalidatesProjection() throws IOException {
		sample();
		var ref = service.tree(id).events().get(1).input();
		Files.writeString(((FileRunStore) journal.store()).directory(id).resolve(ref.id() + ".json"), "invalid");
		assertThrows(IOException.class, () -> service.payload(id, ref.id()));
		assertEquals("DAMAGED", service.summary(id).persistence());
	}

	@Test
	void denominatorsAndPercentiles() throws IOException {
		sample();
		var m = service.statistics("model", Map.of("model", "one")).get(0);
		assertEquals(1, m.modelCalls());
		assertEquals(2, m.attempts());
		assertEquals(1, m.requestFailures());
		assertEquals(1, m.httpRetries());
		assertEquals(1, m.missingUsage());
		assertEquals(10L, m.input());
		assertEquals(2L, m.output());
		assertEquals(3L, m.cached());
		assertEquals(10L, m.p50Ns());
		assertEquals(20L, m.p95Ns());
		assertEquals(15.0, m.averageNs());
		var s = service.statistics("node", Map.of()).get(0);
		assertEquals(24L, s.total());
		assertEquals(1, s.count());
		assertEquals(2, s.modelCalls());
		assertEquals(4, s.attempts());
		assertEquals(1.0, s.integrityRatio());
		assertTrue(service.list(Map.of("minTokens", "1")).isEmpty());
	}

	@Test
	void filtersTreePagingAndExport() throws IOException {
		sample();
		var f = Map.of("from", "2020-01-01T00:00:00Z", "model", "two", "run", id.toString(), "node", "Recall",
				"provider", "p", "status", "COMPLETED");
		assertEquals(List.of(id), service.list(f).stream().map(RunIndex.Summary::runId).toList());
		assertEquals(1,
				service.rows("attempt", Map.of("rowStatus", "COMPLETED", "temperature", "0", "model", "one"))
					.size());
		assertEquals(3, service.timeline(id, Map.of("offset", "2", "limit", "1")).get(0).sequenceNo());
		assertEquals(1,
				service.tree(id).children().get(service.tree(id).events().get(0).eventId()).size());
		assertEquals(2, service.statisticsCsv("model", Map.of()).lines().skip(1).count());
		assertEquals(service.summary(id).events() + 1,
				service.export("events", Map.of("run", id.toString())).lines().count());
		assertFalse(service.export("summaries", Map.of()).contains("xxxxx"));
		var ref = service.rows("node", Map.of()).get(0).start().input();
		assertTrue(service.payload(id, ref.id()).length > 50000);
		assertEquals(1, service.rebuild());
	}

	@Test
	void publicRecordsAndLimits() throws IOException {
		sample();
		var ref = service.tree(id).events().get(1).input().id();
		assertTrue(service.payload(id, ref).length > 0);
		assertThrows(RunQueryService.MissingRecordException.class, () -> service.payload(id, UUID.randomUUID()));
		assertTrue(service.export("events", Map.of("run", id.toString())).contains(id.toString()));
		assertThrows(IllegalArgumentException.class, () -> service.list(Map.of("limit", "201")));
		assertThrows(IllegalArgumentException.class, () -> service.list(Map.of("sort", "../")));
		assertTrue(service.list(Map.of("model", "' OR 1=1")).isEmpty());
	}

	@Test
	void recheckCorruptionAndOrphans() throws IOException {
		sample();
		FileRunStore files = (FileRunStore) journal.store();
		var ref = service.tree(id).events().get(1).input();
		Files.writeString(files.directory(id).resolve(ref.id() + ".json"), "changed");
		assertThrows(IOException.class, () -> service.payload(id, ref.id()));
		files.save(id, "orphan");
		service.rebuild();
		assertEquals("DAMAGED", service.summary(id).persistence());
		var plan = new ArchiveMaintenance(files, properties.getRunRecording())
			.preview(Instant.now().plusSeconds(9999999));
		assertEquals(List.of(id), plan.inspect());
		assertEquals(1, plan.orphanPayloads());
		assertTrue(plan.eligible().isEmpty());
	}

	@Test
	void restartWithoutTerminalEvent() throws IOException {
		journal.start("r", false, "agent", null, "q", "1", "s");
		assertEquals("OPEN", service.summary(id).integrity());
		journal.close();
		setup();
		assertEquals("INCOMPLETE", service.summary(id).integrity());
		assertEquals(Status.RUNNING, service.summary(id).status());
	}

	@Test
	void oldRecordsRemainQueryable() throws IOException {
		journal.close();
		var legacy = new FileRunStore(dir.resolve("old"));
		new RunJournal(legacy).start("r", false, "agent", null, "q").finish(Status.COMPLETED, null, "answer");
		var read = new RunQueryService(new RunJournal(legacy));
		assertEquals(4, read.tree(id).events().size());
		assertEquals(1, read.list(Map.of()).size());
	}

	@Test
	void overviewUsesWholeRunsAndPreservesMissingUsage() throws IOException {
		sample();
		var f = Map.of("model", "one");
		var view = service.overview(f);
		assertEquals(24L, view.totals().total());
		assertEquals(2L, view.totals().modelCalls());
		assertEquals(4L, view.totals().attempts());
		assertEquals(2L, view.totals().missingUsage());
		assertEquals(24L, view.trend().get(0).total());
		assertEquals(24L, service.records(f).items().get(0).metrics().total());
		org.junit.jupiter.api.Assertions.assertNull(service.overview(Map.of("model", "absent")).totals());
	}

}
