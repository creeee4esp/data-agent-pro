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

import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class NodeRecordingTest {

	@TempDir
	Path dir;

	private RunJournal journal;

	private NodeTracingLifecycleListener listener;

	@BeforeEach
	void setup() {
		journal = new RunJournal(new FileRunStore(dir));
		listener = new NodeTracingLifecycleListener(OpenTelemetry.noop().getTracer("test"),
				mock(LangfuseService.class));
		listener.configureJournal(journal);
	}

	@Test
	void managedGraphObservesSerialStateOnlyAfterActualMerge() throws Exception {
		var properties = new com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties();
		properties.getRunRecording().setEnabled(true);
		properties.getRunRecording().setManaged(true);
		properties.getRunRecording().setDirectory(dir.toString());
		try (var recording = new RunJournal(properties)) {
			listener.configureJournal(recording);
			var run = recording.start("merged", false, "graph", null, "request");
			var graph = new StateGraph(() -> Map.of("x", new ReplaceStrategy(), "y", new ReplaceStrategy()))
				.addNode("produce", listener.traceAction("produce", state -> Map.of("y", 2)))
				.addEdge(StateGraph.START, "produce")
				.addEdge("produce", StateGraph.END)
				.compile(CompileConfig.builder().withLifecycleListener(listener).build());
			graph.stream(Map.of("x", 1), run.attach(RunnableConfig.builder().threadId("merged").build()))
				.blockLast(Duration.ofSeconds(10));
			run.finish(RunStore.Status.COMPLETED, null, "done");
			var id = RunJournal.runId("merged");
			var history = recording.store().read(id);
			var merged = history.events()
				.stream()
				.filter(e -> "NODE_STATE_MERGED".equals(e.type()))
				.findFirst()
				.orElseThrow();
			var after = new ObjectMapper().readTree(recording.store().load(id, merged.mergedState()));
			assertEquals(1, after.path("x").intValue());
			assertEquals(2, after.path("y").intValue());
			assertEquals(history.events().get(4).eventId(), merged.parentEventId());
			assertTrue(history.issues().isEmpty());
		}
	}

	@Test
	void compiledGraphKeepsActualDeltasSeparateFromInputsAcrossReactorHops() throws Exception {
		// 使用真实编译图。第二节点只返回 y，不能把继承的 x 当作第二节点的输出。
		var execution = journal.start("stream", false, "test", null, "q");
		var config = execution.attach(RunnableConfig.builder().threadId("stream").build());
		var seen = new AtomicReference<RunJournal.Identity>();
		var graph = new StateGraph(() -> Map.of("x", new ReplaceStrategy(), "y", new ReplaceStrategy()))
			.addNode("first", listener.traceAction("first", state -> Map.of("x", List.of(1, 2))))
			.addNode("second", listener.traceAction("second", state -> {
				var stream = Flux.just("input")
					.publishOn(Schedulers.parallel())
					.flatMap(item -> Flux.deferContextual(view -> {
						seen.set(RunJournal.identity(view.get(NodeTracingLifecycleListener.REACTOR_CONTEXT_KEY)));
						return Flux.just(GraphResponse.done(Map.of("y", Map.of("count", 2))));
					}))
					.subscribeOn(Schedulers.boundedElastic());
				return Map.of("stream", stream);
			}))
			.addEdge(StateGraph.START, "first")
			.addEdge("first", "second")
			.addEdge("second", StateGraph.END)
			.compile(CompileConfig.builder()
				.withLifecycleListener(listener)
				.saverConfig(SaverConfig.builder().register(MemorySaver.builder().build()).build())
				.build());
		var output = graph.stream(Map.of(), config).blockLast(Duration.ofSeconds(10));
		assertEquals(Map.of("count", 2), output.state().value("y").orElseThrow());
		execution.finish(Status.COMPLETED, null, "answer");
		var store = new FileRunStore(dir);
		var id = RunJournal.runId("stream");
		var history = store.read(id);
		assertEquals(List.of(), history.issues());
		var events = history.events();
		assertEquals(8, events.size());
		var before = events.get(5);
		var end = events.get(6);
		assertEquals("second", end.node().nodeId());
		assertEquals(Status.COMPLETED, end.status());
		assertEquals(before.node(), end.node());
		assertEquals(before.node(), seen.get().node());
		assertEquals(before.executionId(), seen.get().executionId());
		assertEquals(id, seen.get().runId());
		assertEquals(before.eventId(), end.parentEventId());
		assertEquals(RunStore.Capture.NOT_COLLECTED, end.mergedState().status());
		var json = new ObjectMapper();
		assertEquals(2, json.readTree(store.load(id, before.input())).at("/x/1").intValue());
		var delta = json.readTree(store.load(id, end.output()));
		assertFalse(delta.has("x"));
		assertEquals(2, delta.at("/y/count").intValue());
		assertTrue(end.durationNs() >= 0);
	}

	@Test
	void concurrentSameNameAndDifferentRunsRemainIsolated() throws Exception {
		var pool = Executors.newFixedThreadPool(6);
		try {
			var barrier = new CyclicBarrier(6);
			var work = new java.util.ArrayList<CompletableFuture<Void>>();
			var runs = List.of(journal.start("one", false, "graph", null, "1"),
					journal.start("two", false, "graph", null, "2"));
			for (int i = 0; i < 6; i++) {
				String thread = i < 3 ? "one" : "two";
				String node = i % 3 == 2 ? "other" : "same";
				var exec = runs.get(i / 3);
				var config = exec.attach(RunnableConfig.builder().threadId(thread).build());
				work.add(CompletableFuture.runAsync(() -> {
					listener.traceAction(node, state -> {
						var current = RunJournal.identity(Context.current());
						barrier.await(10, TimeUnit.SECONDS);
						assertEquals(RunJournal.runId(thread), current.runId());
						return Map.of("node", current.node().nodeExecutionId().toString());
					}).apply(new OverAllState(), config).join();
					assertNull(RunJournal.identity(Context.current()));
				}, pool));
			}
			CompletableFuture.allOf(work.toArray(CompletableFuture[]::new)).get(15, TimeUnit.SECONDS);
			runs.forEach(exec -> exec.finish(Status.COMPLETED, null, null));
			for (var thread : List.of("one", "two")) {
				var id = RunJournal.runId(thread);
				var events = journal.store().read(id).events();
				var endings = events.stream().filter(e -> "NODE_ENDED".equals(e.type())).toList();
				assertEquals(3, endings.stream().map(e -> e.node().nodeExecutionId()).distinct().count());
				assertEquals(List.of(1, 2),
						endings.stream()
							.filter(e -> "same".equals(e.node().nodeId()))
							.map(e -> e.node().attempt())
							.sorted()
							.toList());
				for (var event : endings) {
					var data = new ObjectMapper().readTree(journal.store().load(id, event.output()));
					assertEquals(event.node().nodeExecutionId().toString(), data.path("node").textValue());
				}
				for (int i = 0; i < events.size(); i++) {
					assertEquals(i + 1, events.get(i).sequenceNo());
				}
			}
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void retryAfterFailureRestoresWorkerAndParent() throws Exception {
		var executor = Executors.newSingleThreadExecutor();
		try {
			var exec = journal.start("retry", false, "graph", null, "q");
			var config = exec.attach(RunnableConfig.builder().threadId("retry").build());
			var wrapped = Context.taskWrapping(executor);
			var error = new IllegalStateException("synthetic");
			var failed = listener.traceAction("same", state -> {
				assertEquals("same",
						wrapped.submit(() -> RunJournal.identity(Context.current()).node().nodeId()).get());
				throw error;
			}).apply(new OverAllState(), config);
			assertSame(error, assertThrows(java.util.concurrent.CompletionException.class, failed::join).getCause());
			assertNull(executor.submit(() -> RunJournal.identity(Context.current())).get());
			listener.traceAction("same", state -> Map.of("ok", true)).apply(new OverAllState(), config).join();
			exec.finish(Status.COMPLETED, null, null);
			var events = journal.store().read(RunJournal.runId("retry")).events();
			assertEquals(Status.FAILED, events.get(4).status());
			assertEquals(IllegalStateException.class.getName(), events.get(4).error());
			assertEquals(2, events.get(6).node().attempt());
			assertEquals(Status.COMPLETED, events.get(6).status());
		}
		finally {
			executor.shutdownNow();
		}
	}

	@Test
	void streamFailureAndCancellationEndOnce() throws Exception {
		var exec = journal.start("stop", false, "graph", null, "q");
		var config = exec.attach(RunnableConfig.builder().threadId("stop").build());
		var failed = listener
			.traceAction("attempt",
					state -> Map.of("stream",
							Flux.just(GraphResponse.error(new IllegalArgumentException("synthetic")))))
			.apply(new OverAllState(), config)
			.join();
		((Flux<?>) failed.get("stream")).blockLast(Duration.ofSeconds(2));
		var pending = listener.traceAction("attempt", state -> Map.of("stream", Flux.never()))
			.apply(new OverAllState(), config)
			.join();
		var subscription = ((Flux<?>) pending.get("stream")).subscribe();
		subscription.dispose();
		exec.finish(Status.CANCELLED, null, null);
		var nodes = journal.store()
			.read(RunJournal.runId("stop"))
			.events()
			.stream()
			.filter(e -> e.type().equals("NODE_ENDED"))
			.toList();
		assertEquals(List.of(Status.FAILED, Status.CANCELLED), nodes.stream().map(RunStore.Event::status).toList());
		assertEquals(2, nodes.get(1).node().attempt());
	}

	@Test
	void nestedNodeHasParentAndMixedOutputKeepsBothWrites() throws Exception {
		var exec = journal.start("nested", false, "graph", null, "q");
		var config = exec.attach(RunnableConfig.builder().threadId("nested").build());
		var result = listener.traceAction("outer", state -> {
			listener.traceAction("inner", child -> Map.of()).apply(state, config).join();
			return Map.of("x", 1, "stream", Flux.just(GraphResponse.done(Map.of("x", 2))));
		}).apply(new OverAllState(), config).join();
		((Flux<?>) result.get("stream")).blockLast(Duration.ofSeconds(2));
		exec.finish(Status.COMPLETED, null, null);
		var id = RunJournal.runId("nested");
		var events = journal.store().read(id).events();
		assertEquals(events.get(3).node().nodeExecutionId(), events.get(4).node().parentNodeExecutionId());
		assertEquals(events.get(3).eventId(), events.get(4).parentEventId());
		var delta = new ObjectMapper().readTree(journal.store().load(id, events.get(6).output()));
		assertEquals(1, delta.at("/immediate/x").intValue());
		assertEquals(2, delta.at("/deferred/x").intValue());
	}

}
