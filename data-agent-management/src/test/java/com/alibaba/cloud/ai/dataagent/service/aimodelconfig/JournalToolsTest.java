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
package com.alibaba.cloud.ai.dataagent.service.aimodelconfig;

import com.alibaba.cloud.ai.dataagent.service.run.FileRunStore;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Event;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.support.ToolCallbacks;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

class JournalToolsTest {

	@TempDir
	Path directory;

	private final ObjectMapper mapper = new ObjectMapper();

	private List<Event> read(UUID id) throws IOException {
		var history = new FileRunStore(directory).read(id);
		assertEquals(List.of(), history.issues());
		return history.events();
	}

	@Test
	void parseFailureRetriesAndFormattedDeliveryPreserveEveryAttempt() throws IOException {
		var journal = InteractionSessionTest.journal(directory);
		var recorder = journal.recorder(Context.root(), "test");
		var tools = new JournalTools(recorder);
		var proposal = tools.new Proposal(null, null, null, "p", "lookup", "{", 0, 0);
		var timeout = new CompletionException(new TimeoutException("credential=forbidden"));
		assertSame(timeout, assertThrows(CompletionException.class, () -> proposal.invoke("{}", () -> {
			throw timeout;
		})));
		assertThrows(CancellationException.class, () -> proposal.invoke("{}", () -> {
			throw new CancellationException();
		}));
		assertThrows(IllegalArgumentException.class, () -> proposal.invoke("{}", () -> {
			throw new IllegalArgumentException(new JsonParseException(null, "failed"));
		}));
		String large = "大".repeat(100000);
		assertEquals(large, proposal.invoke("{}", () -> large));
		recorder.close(Status.COMPLETED, null);
		var events = read(recorder.owner().runId());
		assertEquals(1, events.stream().filter(e -> e.type().equals("TOOL_ARGUMENTS_INVALID")).count());
		var ends = events.stream().filter(e -> e.type().startsWith("TOOL_EXECUTION_") && e.endTime() != null).toList();
		assertEquals(List.of(Status.TIMED_OUT, Status.CANCELLED, Status.FAILED, Status.COMPLETED),
				ends.stream().map(Event::status).toList());
		assertEquals(List.of(1, 2, 3, 4), ends.stream().map(e -> e.interaction().attemptNo()).toList());
		assertEquals(4, ends.stream().map(e -> e.interaction().toolExecutionId()).distinct().count());
		assertEquals("serialization_error", ends.get(2).interaction().outcome());
		assertEquals(large,
				mapper.readTree(journal.store().load(recorder.owner().runId(), ends.get(3).output())).asText());
	}

	@Test
	void parallelToolsKeepDeclaredOrderEvenIfSecondFinishesFirst() throws IOException {
		var journal = InteractionSessionTest.journal(directory);
		var recorder = journal.recorder(Context.root(), "test");
		var tools = new JournalTools(recorder);
		tools.propose(mapper.readTree("""
				{"choices":[{"message":{"tool_calls":[
				{"id":"a","function":{"name":"same","arguments":"{}"}},
				{"id":"b","function":{"name":"same","arguments":"{}"}}]}}]}
				"""), UUID.randomUUID(), UUID.randomUUID(), recorder.owner().eventId(), 0);
		var a = tools.find("a", "same");
		var b = tools.find("b", "same");
		var ready = new CompletableFuture<Void>();
		var done = new CompletableFuture<String>();
		var first = CompletableFuture.supplyAsync(() -> a.invoke("{}", () -> {
			ready.complete(null);
			return done.join() + "-first";
		}));
		ready.join();
		done.complete(b.invoke("{}", () -> "second"));
		assertEquals("second-first", first.join());
		var deliveries = tools.deliver(mapper.readTree("""
				{"messages":[{"role":"tool","tool_call_id":"b","content":"changed"},
				{"role":"tool","tool_call_id":"a","content":"second-first"}]}
				"""), UUID.randomUUID(), UUID.randomUUID(), recorder.owner().eventId());
		assertEquals(List.of("transformed", "unchanged"), deliveries.stream().map(d -> d.detail().outcome()).toList());
		tools.confirm(deliveries, Status.COMPLETED, null);
		recorder.close(Status.COMPLETED, null);
		var events = read(recorder.owner().runId());
		assertEquals(List.of(a.id, b.id),
				events.stream()
					.filter(e -> e.type().equals("TOOL_CALL_PROPOSED"))
					.map(e -> e.interaction().toolCallId())
					.toList());
		assertEquals(List.of(b.id, a.id),
				events.stream()
					.filter(e -> e.type().equals("TOOL_EXECUTION_COMPLETED"))
					.map(e -> e.interaction().toolCallId())
					.toList());
	}

	@Test
	void concurrentRunsWithIdenticalExternalIdsStayIsolated() throws IOException {
		var journal = InteractionSessionTest.journal(directory);
		var futures = List.of("left", "right").stream().map(name -> CompletableFuture.runAsync(() -> {
			var execution = journal.start(name, false, "graph", null, name);
			var visit = execution.enter("node", "same", Map.of());
			var recorder = journal.recorder(visit.context(Context.root()), "test");
			var tools = new JournalTools(recorder);
			tools.new Proposal(null, null, null, "reused", "same", "{}", 0, 0).invoke("{}", () -> name);
			visit.end(Status.COMPLETED, null, name);
			execution.finish(Status.COMPLETED, null, name);
		})).toList();
		futures.forEach(CompletableFuture::join);
		for (String name : List.of("left", "right")) {
			var event = read(RunJournal.runId(name)).stream()
				.filter(e -> e.type().equals("TOOL_EXECUTION_COMPLETED"))
				.findFirst()
				.orElseThrow();
			assertEquals(name, mapper.readTree(journal.store().load(event.runId(), event.output())).asText());
			assertEquals("node", event.node().nodeId());
		}
	}

	@Test
	void redactionCoversParsedArgumentsOriginalTextAndToolResult() throws IOException {
		var journal = InteractionSessionTest.journal(directory);
		var recorder = journal.recorder(Context.root(), "test");
		var tools = new JournalTools(recorder);
		String args = "{\"api_key\":\"forbidden\",\"phone\":\"forbidden\"}";
		tools.new Proposal(null, null, null, "t", "same", args, 0, 0).invoke(args, () -> "password=forbidden");
		recorder.close(Status.COMPLETED, null);
		for (var event : read(recorder.owner().runId())) {
			if (event.interaction() == null)
				continue;
			var ref = event.input() == null ? event.output() : event.input();
			assertEquals(RunStore.Capture.REDACTED, ref.status());
			assertEquals("journal-v2", ref.policyVersion());
			assertFalse(ref.omissions().isEmpty());
			assertFalse(mapper.readTree(journal.store().load(event.runId(), ref)).toString().contains("forbidden"));
		}
	}

	@Test
	void mcpCallbackHasNoInventedModelProposal() throws IOException {
		var journal = InteractionSessionTest.journal(directory);
		var callback = JournalTools.external(journal, ToolCallbacks.from(new InteractionSessionTest.Lookup())[0]);
		assertEquals("\"label-a\"", callback.call("{\"code\":\"a\"}"));
		var events = read(journal.store().runs().get(0));
		var external = events.stream().filter(e -> e.type().equals("TOOL_EXTERNAL_REQUEST")).findFirst().orElseThrow();
		assertNull(external.node());
		assertNull(external.interaction().modelCallId());
		assertEquals(1, events.stream().filter(e -> e.type().equals("TOOL_EXECUTION_COMPLETED")).count());
	}

}
