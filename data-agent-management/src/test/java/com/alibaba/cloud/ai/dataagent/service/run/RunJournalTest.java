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
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

class RunJournalTest {

	@TempDir
	Path dir;

	@Test
	void defaultOff() {
		assertFalse(new RunJournal(new DataAgentProperties()).enabled());
	}

	@Test
	void reopenAndResumeAcrossSegments() throws IOException {
		var journal = new RunJournal(new FileRunStore(dir));
		var exec = journal.start("resume", false, "graph", null, "first");
		var config = exec.attach(RunnableConfig.builder().threadId("resume").build());
		assertSame(exec, journal.lookup(config));
		exec.disconnected();
		var visit = exec.enter("same", "Name", Map.of());
		visit.end(Status.COMPLETED, null, Map.of("answer", 1));
		exec.finish(Status.WAITING_FOR_USER, null, null);
		assertNull(journal.lookup(config));
		var next = new RunJournal(new FileRunStore(dir)).start("resume", true, "graph", null, "ok");
		next.enter("same", "Name", Map.of()).end(Status.COMPLETED, null, Map.of());
		next.finish(Status.COMPLETED, null, "done");
		next.finish(Status.CANCELLED, null, null);
		var history = new FileRunStore(dir).read(RunJournal.runId("resume"));
		assertEquals(java.util.List.of(), history.issues());
		var events = history.events();
		assertEquals(2, events.stream().map(RunStore.Event::executionId).distinct().count());
		assertEquals(1, events.stream().map(RunStore.Event::runId).distinct().count());
		assertEquals("CLIENT_DISCONNECTED", events.get(3).type());
		assertEquals(Status.RUNNING, events.get(3).status());
		assertEquals(Status.WAITING_FOR_USER, events.get(6).status());
		assertEquals("RUN_RESUMED", events.get(7).type());
		assertEquals(2, events.get(9).node().attempt());
		assertEquals(Status.COMPLETED, events.get(11).status());
		assertEquals(12, events.size());
		assertEquals(12, events.stream().map(RunStore.Event::eventId).distinct().count());
	}

	@Test
	void diagnoseCrashAndMissingBody() throws IOException {
		var store = new FileRunStore(dir);
		var exec = new RunJournal(store).start("crash", false, "graph", null, "request");
		var id = RunJournal.runId("crash");
		var visit = exec.enter("id", "name", Map.of());
		assertEquals("id", RunJournal.identity(visit.context(Context.root())).node().nodeId());
		assertTrue(new FileRunStore(dir).read(id).issues().contains("UNFINISHED"));
		exec.finish(Status.INTERRUPTED, new InterruptedException(), null);
		var events = store.read(id).events();
		assertEquals(Status.INTERRUPTED, events.get(4).status());
		// 仅在 JUnit 临时目录模拟正文缺失。
		var ref = events.get(3).input();
		Files.move(dir.resolve(id.toString()).resolve(ref.id() + ".json"), dir.resolve("lost"));
		assertTrue(store.read(id).issues().contains("PAYLOAD_LOST_OR_CHANGED:" + ref.id()));
	}

	@Test
	void serializationAndDiskErrorsDoNotReplaceBusinessOutcome() throws IOException {
		var store = new FileRunStore(dir);
		var exec = new RunJournal(store).start("io", false, "graph", null, "req");
		var broken = new AbstractMap<String, Object>() {
			@Override
			public Set<Entry<String, Object>> entrySet() {
				throw new IllegalArgumentException("synthetic");
			}
		};
		exec.enter("a", "a", broken).end(Status.FAILED, new IllegalArgumentException(), null);
		exec.finish(Status.FAILED, new IllegalArgumentException(), null);
		var history = store.read(RunJournal.runId("io"));
		assertEquals(RunStore.Capture.FAILED, history.events().get(3).input().status());
		assertTrue(history.events().get(5).writeGap());
		assertEquals(Status.FAILED, history.events().get(5).status());
		var blocked = Files.createFile(dir.resolve("not-a-directory"));
		var live = new RunJournal(new FileRunStore(blocked)).start("fail", false, "graph", null, "x");
		assertDoesNotThrow(() -> live.finish(Status.COMPLETED, null, "ok"));
	}

	@Test
	void timeoutAndStopRemainDistinct() throws IOException {
		var store = new FileRunStore(dir);
		assertEquals(Status.TIMED_OUT, RunJournal.failure(new IllegalStateException(new TimeoutException())));
		for (Status status : java.util.List.of(Status.TIMED_OUT, Status.CANCELLED, Status.FAILED)) {
			var exec = new RunJournal(store).start(status.name(), false, "graph", null, "q");
			exec.finish(status, null, null);
			assertEquals(status, store.read(RunJournal.runId(status.name())).events().get(3).status());
		}
	}

	@Test
	void processExitAfterNodeEndIsStillUnfinished() throws Exception {
		var store = new FileRunStore(dir);
		var execution = new RunJournal(store).start("exit", false, "graph", null, "request");
		execution.enter("x", "step", Map.of()).end(Status.COMPLETED, null, Map.of("ok", 1));
		assertTrue(new FileRunStore(dir).read(RunJournal.runId("exit")).issues().contains("UNFINISHED"));
	}

	@Test
	void credentialsInsideNestedTextNeverEnterPayload() throws Exception {
		var store = new FileRunStore(dir);
		var run = RunJournal.runId("test");
		var ref = store.save(run,
				Map.of("message", "{\"client_secret\":\"forbidden\"}", "extra", "DEEPSEEK_API_KEY=forbidden", "context",
						"{\"accessToken\":\"forbidden\"}", "reasoning", "hidden", "query", "密码：forbidden"));
		var text = new String(store.load(run, ref), java.nio.charset.StandardCharsets.UTF_8);
		assertFalse(text.contains("forbidden"));
		assertFalse(text.contains("hidden"));
	}

}
