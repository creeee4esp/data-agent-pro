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
package com.alibaba.cloud.ai.dataagent.service.graph;

import com.alibaba.cloud.ai.dataagent.dto.GraphRequest;
import com.alibaba.cloud.ai.dataagent.enums.GraphEventType;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.MultiTurnContextManager;
import com.alibaba.cloud.ai.dataagent.service.graph.rewind.RewindRouter;
import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.vo.GraphNodeResponse;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import io.opentelemetry.api.trace.Span;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.HUMAN_FEEDBACK_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.USER_STEERING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 暂停 / 恢复（docs/specs/2026-12-22-run-pause-steer-spec.md）在 {@link GraphServiceImpl}
 * 一层的行为。图本身用 mock。
 */
class GraphServiceImplPauseTest {

	private CompiledGraph compiledGraph;

	private BaseCheckpointSaver checkpointSaver;

	private MultiTurnContextManager multiTurnContextManager;

	private LangfuseService langfuseReporter;

	private NodeTracingLifecycleListener nodeTracingLifecycleListener;

	private InMemoryRunControlRegistry registry;

	private DataAgentProperties properties;

	private ExecutorService executor;

	private GraphServiceImpl graphService;

	private com.alibaba.cloud.ai.dataagent.service.chat.TurnService turnService;

	@BeforeEach
	void setUp() throws Exception {
		compiledGraph = mock(CompiledGraph.class);
		checkpointSaver = mock(BaseCheckpointSaver.class);
		multiTurnContextManager = mock(MultiTurnContextManager.class);
		langfuseReporter = mock(LangfuseService.class);
		nodeTracingLifecycleListener = mock(NodeTracingLifecycleListener.class);
		registry = new InMemoryRunControlRegistry();
		properties = new DataAgentProperties();
		executor = Executors.newSingleThreadExecutor();

		when(langfuseReporter.startLLMSpan(anyString(), any())).thenReturn(mock(Span.class));
		when(multiTurnContextManager.buildContext(anyString())).thenReturn("(无)");

		StateGraph stateGraph = mock(StateGraph.class);
		when(stateGraph.compile(any())).thenReturn(compiledGraph);
		turnService = TurnServiceMocks.stub();
		graphService = new GraphServiceImpl(stateGraph, CompileConfig.builder().build(), checkpointSaver, executor,
				multiTurnContextManager, langfuseReporter, nodeTracingLifecycleListener, registry, properties,
				mock(RewindRouter.class), turnService,
				mock(com.alibaba.cloud.ai.dataagent.service.chat.SessionTitleService.class));
	}

	@AfterEach
	void tearDown() {
		executor.shutdownNow();
	}

	private static Checkpoint checkpoint(String nodeId, String nextNodeId, Map<String, Object> state) {
		return Checkpoint.builder().nodeId(nodeId).nextNodeId(nextNodeId).state(state).build();
	}

	@SuppressWarnings("unchecked")
	private static StreamingOutput<?> streamingOutput(String node, String chunk) {
		StreamingOutput<Object> output = mock(StreamingOutput.class);
		when(output.node()).thenReturn(node);
		when(output.chunk()).thenReturn(chunk);
		when(output.state()).thenReturn(new OverAllState());
		return output;
	}

	/** 订阅 sink，记下收到的每个事件；第一个节点输出到达时放行 latch（开头的 TURN_STARTED 不算）。 */
	private static List<GraphNodeResponse> collect(Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink,
			CountDownLatch firstEvent, CountDownLatch completed) {
		List<GraphNodeResponse> events = new CopyOnWriteArrayList<>();
		sink.asFlux().subscribe(sse -> {
			events.add(sse.data());
			if (sse.data() == null || sse.data().getEventType() != GraphEventType.TURN_STARTED) {
				firstEvent.countDown();
			}
		}, e -> completed.countDown(), completed::countDown);
		return events;
	}

	private GraphRequest newRequest(String conversationId) {
		return GraphRequest.builder().agentId("1").conversationId(conversationId).query("查询销售额").build();
	}

	/** 启动一次运行：先输出一段 SqlGenerateNode 的内容，然后一直不结束（模拟正在生成）。 */
	private String startRunningSqlGeneration(Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink,
			CountDownLatch cancelled) throws Exception {
		Flux<NodeOutput> flux = Flux.<NodeOutput>just(streamingOutput("SqlGenerateNode", "SELECT"))
			.concatWith(Flux.<NodeOutput>never().doOnCancel(cancelled::countDown));
		when(compiledGraph.stream(anyMap(), any(RunnableConfig.class))).thenReturn(flux);
		when(checkpointSaver.get(any(RunnableConfig.class)))
			.thenReturn(Optional.of(checkpoint(PLANNER_NODE, SQL_GENERATE_NODE, new HashMap<>())));
		GraphRequest request = newRequest("conv-1");
		graphService.graphStreamProcess(sink, request);
		return request.getThreadId();
	}

	@Test
	void pause_runningRun_cancelsRunKeepsCheckpointAndEmitsPausedEvent() throws Exception {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		CountDownLatch firstEvent = new CountDownLatch(1);
		CountDownLatch completed = new CountDownLatch(1);
		CountDownLatch cancelled = new CountDownLatch(1);
		List<GraphNodeResponse> events = collect(sink, firstEvent, completed);
		String threadId = startRunningSqlGeneration(sink, cancelled);
		assertTrue(firstEvent.await(2, TimeUnit.SECONDS));

		PauseResult result = graphService.pauseStreamProcessing(threadId);

		assertEquals(PauseResult.Status.PAUSED, result.getStatus());
		assertEquals(SQL_GENERATE_NODE, result.getRun().getInterruptedNode());
		assertEquals("SqlGenerateNode-1", result.getRun().getInterruptedStepId());
		assertEquals(1, result.getRun().getInterruptedAttempt());
		assertTrue(cancelled.await(2, TimeUnit.SECONDS), "graph subscription must be disposed");
		assertTrue(completed.await(2, TimeUnit.SECONDS), "SSE must complete after PAUSED");
		GraphNodeResponse paused = events.stream()
			.filter(e -> e.getEventType() == GraphEventType.PAUSED)
			.findFirst()
			.orElseThrow(() -> new AssertionError(events.toString()));
		assertEquals(SQL_GENERATE_NODE, paused.getNodeName());
		assertEquals("SqlGenerateNode-1", paused.getStepId());
		assertTrue(events.get(events.size() - 1).isComplete(), events.toString());
		assertTrue(registry.findPaused(threadId).isPresent());
		verify(turnService).paused(threadId);
		verify(checkpointSaver, never()).release(any(RunnableConfig.class));
		verify(multiTurnContextManager, never()).discardPending(anyString());
		verify(multiTurnContextManager, never()).finishTurn(anyString());
		verify(nodeTracingLifecycleListener).interruptThread(threadId);
		verify(nodeTracingLifecycleListener, never()).discardThread(anyString());
		verify(langfuseReporter).endSpanPaused(any(), eq(threadId), anyString());
	}

	@Test
	void pause_thenClientDisconnect_doesNotStopOrReleaseCheckpoint() throws Exception {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		CountDownLatch firstEvent = new CountDownLatch(1);
		collect(sink, firstEvent, new CountDownLatch(1));
		String threadId = startRunningSqlGeneration(sink, new CountDownLatch(1));
		assertTrue(firstEvent.await(2, TimeUnit.SECONDS));

		graphService.pauseStreamProcessing(threadId);
		graphService.clientDisconnected(threadId, sink);

		verify(checkpointSaver, never()).release(any(RunnableConfig.class));
		verify(multiTurnContextManager, never()).discardPending(anyString());
		assertTrue(registry.findPaused(threadId).isPresent());
	}

	@Test
	void pause_partialOutputBelongsToAnotherNode_hasNoStepId() throws Exception {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		CountDownLatch firstEvent = new CountDownLatch(1);
		collect(sink, firstEvent, new CountDownLatch(1));
		String threadId = startRunningSqlGeneration(sink, new CountDownLatch(1));
		assertTrue(firstEvent.await(2, TimeUnit.SECONDS));
		// SQL 已生成完，正在跑下一个节点（还没有输出）
		when(checkpointSaver.get(any(RunnableConfig.class)))
			.thenReturn(Optional.of(checkpoint(SQL_GENERATE_NODE, "SQL_GUARD_NODE", new HashMap<>())));

		PauseResult result = graphService.pauseStreamProcessing(threadId);

		assertEquals("SQL_GUARD_NODE", result.getRun().getInterruptedNode());
		assertNull(result.getRun().getInterruptedStepId());
	}

	@Test
	void pause_unknownThread_isNotRunning() {
		when(checkpointSaver.get(any(RunnableConfig.class))).thenReturn(Optional.empty());

		assertEquals(PauseResult.Status.NOT_RUNNING, graphService.pauseStreamProcessing("nope").getStatus());
		assertEquals(PauseResult.Status.NOT_RUNNING, graphService.pauseStreamProcessing(null).getStatus());
	}

	@Test
	void pause_threadWaitingForPlanReview_isRejected() {
		when(checkpointSaver.get(any(RunnableConfig.class)))
			.thenReturn(Optional.of(checkpoint(PLANNER_NODE, HUMAN_FEEDBACK_NODE, new HashMap<>())));

		assertEquals(PauseResult.Status.AWAITING_HUMAN_FEEDBACK,
				graphService.pauseStreamProcessing("review-thread").getStatus());
	}

	@Test
	void pause_beforeFirstCheckpoint_isRejectedAndRunKeepsGoing() throws Exception {
		CountDownLatch cancelled = new CountDownLatch(1);
		CountDownLatch subscribed = new CountDownLatch(1);
		when(compiledGraph.stream(anyMap(), any(RunnableConfig.class))).thenReturn(
				Flux.<NodeOutput>never().doOnSubscribe(s -> subscribed.countDown()).doOnCancel(cancelled::countDown));
		when(checkpointSaver.get(any(RunnableConfig.class))).thenReturn(Optional.empty());
		GraphRequest request = newRequest("conv-early");
		graphService.graphStreamProcess(Sinks.many().unicast().onBackpressureBuffer(), request);
		assertTrue(subscribed.await(2, TimeUnit.SECONDS));

		PauseResult result = graphService.pauseStreamProcessing(request.getThreadId());

		assertEquals(PauseResult.Status.NOT_PAUSABLE, result.getStatus());
		assertFalse(cancelled.await(200, TimeUnit.MILLISECONDS));
		assertFalse(registry.findPaused(request.getThreadId()).isPresent());
	}

	@Test
	void pause_twice_returnsExistingPausedRun() throws Exception {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		CountDownLatch firstEvent = new CountDownLatch(1);
		collect(sink, firstEvent, new CountDownLatch(1));
		String threadId = startRunningSqlGeneration(sink, new CountDownLatch(1));
		assertTrue(firstEvent.await(2, TimeUnit.SECONDS));

		graphService.pauseStreamProcessing(threadId);
		PauseResult again = graphService.pauseStreamProcessing(threadId);

		assertEquals(PauseResult.Status.PAUSED, again.getStatus());
		assertEquals(SQL_GENERATE_NODE, again.getRun().getInterruptedNode());
	}

	private PausedRun pausedRun(String threadId, String interruptedNode) {
		Map<String, Integer> attempts = new HashMap<>();
		attempts.put("SqlGenerateNode", 1);
		PausedRun run = PausedRun.builder()
			.threadId(threadId)
			.conversationId("conv-1")
			.agentId("1")
			.pausedAt(Instant.now())
			.interruptedNode(interruptedNode)
			.interruptedStepId("SqlGenerateNode-5")
			.interruptedAttempt(1)
			.stepSequence(5)
			.nodeAttempts(attempts)
			.build();
		registry.savePaused(run);
		return run;
	}

	private GraphRequest resumeRequest(String threadId, String steerText) {
		return GraphRequest.builder()
			.agentId("1")
			.conversationId("conv-1")
			.threadId(threadId)
			.query("查询销售额")
			.resume(true)
			.steerText(steerText)
			.build();
	}

	@Test
	@SuppressWarnings("unchecked")
	void resume_withSteering_appendsHintAndResumesFromCheckpoint() throws Exception {
		pausedRun("run-1", SQL_GENERATE_NODE);
		Map<String, Object> state = new HashMap<>();
		List<Map<String, Object>> existing = new ArrayList<>();
		existing.add(Map.of("seq", 1, "text", "只看华东区"));
		state.put(USER_STEERING, existing);
		state.put(com.alibaba.cloud.ai.dataagent.constant.Constant.TURN_ID, "turn-1");
		when(checkpointSaver.get(any(RunnableConfig.class)))
			.thenReturn(Optional.of(checkpoint(PLANNER_NODE, SQL_GENERATE_NODE, state)));
		when(compiledGraph.updateState(any(RunnableConfig.class), anyMap()))
			.thenReturn(RunnableConfig.builder().threadId("run-1").checkPointId("cp").build());
		StreamingOutput<?> rerunOutput = streamingOutput("SqlGenerateNode", "SELECT 2");
		when(compiledGraph.stream(isNull(), any(RunnableConfig.class))).thenReturn(Flux.just(rerunOutput));
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		CountDownLatch completed = new CountDownLatch(1);
		List<GraphNodeResponse> events = collect(sink, new CountDownLatch(1), completed);

		graphService.graphStreamProcess(sink, resumeRequest("run-1", " 扣掉退款 "));
		assertTrue(completed.await(2, TimeUnit.SECONDS));

		ArgumentCaptor<Map<String, Object>> update = ArgumentCaptor.forClass(Map.class);
		verify(compiledGraph).updateState(any(RunnableConfig.class), update.capture());
		List<Map<String, Object>> steering = (List<Map<String, Object>>) update.getValue().get(USER_STEERING);
		assertEquals(2, steering.size());
		assertEquals("扣掉退款", steering.get(1).get("text"));
		assertEquals(2, steering.get(1).get("seq"));
		assertEquals(SQL_GENERATE_NODE, steering.get(1).get("atNode"));
		verify(multiTurnContextManager).addSteering("conv-1", "扣掉退款");
		// 合并后的全部提示写成本轮的 STEERING 产物
		verify(turnService).recordSteering("turn-1", steering);
		verify(multiTurnContextManager, never()).resetPlannerOutput(anyString());
		verify(langfuseReporter).startLLMSpan(eq("graph-resume"), any());
		GraphNodeResponse rerun = events.stream()
			.filter(e -> "SqlGenerateNode".equals(e.getNodeName()))
			.findFirst()
			.orElseThrow(() -> new AssertionError(events.toString()));
		assertEquals("SqlGenerateNode-6", rerun.getStepId(), "step numbering continues across the pause");
		assertEquals(2, rerun.getAttempt());
		assertFalse(registry.findPaused("run-1").isPresent());
	}

	@Test
	@SuppressWarnings("unchecked")
	void resume_withoutSteering_doesNotTouchSteeringState() throws Exception {
		pausedRun("run-2", SQL_GENERATE_NODE);
		when(checkpointSaver.get(any(RunnableConfig.class)))
			.thenReturn(Optional.of(checkpoint(PLANNER_NODE, SQL_GENERATE_NODE, new HashMap<>())));
		when(compiledGraph.updateState(any(RunnableConfig.class), anyMap()))
			.thenReturn(RunnableConfig.builder().threadId("run-2").checkPointId("cp").build());
		when(compiledGraph.stream(isNull(), any(RunnableConfig.class))).thenReturn(Flux.empty());

		graphService.graphStreamProcess(Sinks.many().unicast().onBackpressureBuffer(), resumeRequest("run-2", ""));

		ArgumentCaptor<Map<String, Object>> update = ArgumentCaptor.forClass(Map.class);
		verify(compiledGraph, timeout(2000)).updateState(any(RunnableConfig.class), update.capture());
		assertFalse(update.getValue().containsKey(USER_STEERING));
		verify(multiTurnContextManager, never()).addSteering(anyString(), anyString());
		verify(turnService, never()).recordSteering(any(), any());
		verify(compiledGraph, timeout(2000)).stream(isNull(), any(RunnableConfig.class));
	}

	@Test
	void resume_interruptedPlanner_resetsPartialPlanInTurnHistory() throws Exception {
		pausedRun("run-3", PLANNER_NODE);
		when(checkpointSaver.get(any(RunnableConfig.class)))
			.thenReturn(Optional.of(checkpoint("FEASIBILITY_ASSESSMENT_NODE", PLANNER_NODE, new HashMap<>())));
		when(compiledGraph.updateState(any(RunnableConfig.class), anyMap()))
			.thenReturn(RunnableConfig.builder().threadId("run-3").checkPointId("cp").build());
		when(compiledGraph.stream(isNull(), any(RunnableConfig.class))).thenReturn(Flux.empty());

		graphService.graphStreamProcess(Sinks.many().unicast().onBackpressureBuffer(), resumeRequest("run-3", null));

		verify(multiTurnContextManager, timeout(2000)).resetPlannerOutput("conv-1");
	}

	@Test
	void resume_noPausedRun_emitsPauseExpiredAndDoesNotRun() throws Exception {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		CountDownLatch completed = new CountDownLatch(1);
		List<GraphNodeResponse> events = collect(sink, new CountDownLatch(1), completed);

		graphService.graphStreamProcess(sink, resumeRequest("gone", "x"));

		assertTrue(completed.await(2, TimeUnit.SECONDS));
		assertTrue(events.stream().anyMatch(e -> e.getEventType() == GraphEventType.PAUSE_EXPIRED), events.toString());
		verify(compiledGraph, never()).stream(any(), any(RunnableConfig.class));
	}

	@Test
	void resume_checkpointAlreadyGone_emitsPauseExpired() throws Exception {
		pausedRun("run-4", SQL_GENERATE_NODE);
		when(checkpointSaver.get(any(RunnableConfig.class))).thenReturn(Optional.empty());
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		CountDownLatch completed = new CountDownLatch(1);
		List<GraphNodeResponse> events = collect(sink, new CountDownLatch(1), completed);

		graphService.graphStreamProcess(sink, resumeRequest("run-4", "x"));

		assertTrue(completed.await(2, TimeUnit.SECONDS));
		assertTrue(events.stream().anyMatch(e -> e.getEventType() == GraphEventType.PAUSE_EXPIRED), events.toString());
		assertFalse(registry.findPaused("run-4").isPresent());
	}

	@Test
	void resume_steeringTooLong_isBadRequest() {
		pausedRun("run-5", SQL_GENERATE_NODE);
		String tooLong = String.join("", Collections.nCopies(2001, "a"));

		ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> graphService
			.graphStreamProcess(Sinks.many().unicast().onBackpressureBuffer(), resumeRequest("run-5", tooLong)));
		assertEquals(HttpStatus.BAD_REQUEST, e.getStatusCode());
		assertTrue(registry.findPaused("run-5").isPresent());
	}

	@Test
	void cleanupExpiredPausedRuns_releasesCheckpointTurnAndTracing() throws Exception {
		properties.getRunControl().setPauseTimeout(Duration.ofMinutes(30));
		registry.savePaused(PausedRun.builder()
			.threadId("old")
			.conversationId("conv-old")
			.pausedAt(Instant.now().minus(Duration.ofMinutes(31)))
			.build());
		registry.savePaused(
				PausedRun.builder().threadId("fresh").conversationId("conv-fresh").pausedAt(Instant.now()).build());

		graphService.cleanupExpiredPausedRuns();

		ArgumentCaptor<RunnableConfig> config = ArgumentCaptor.forClass(RunnableConfig.class);
		verify(checkpointSaver).release(config.capture());
		assertEquals("old", config.getValue().threadId().orElseThrow());
		verify(multiTurnContextManager).discardPending("conv-old");
		verify(nodeTracingLifecycleListener).finishThread("old");
		verify(turnService).expired("old");
		verify(turnService, never()).expired("fresh");
		assertFalse(registry.findPaused("old").isPresent());
		assertTrue(registry.findPaused("fresh").isPresent());
	}

	@Test
	void newQuestion_inConversationWithPausedRun_discardsPausedRun() throws Exception {
		registry.savePaused(
				PausedRun.builder().threadId("paused").conversationId("conv-1").pausedAt(Instant.now()).build());
		when(compiledGraph.stream(anyMap(), any(RunnableConfig.class))).thenReturn(Flux.never());

		graphService.graphStreamProcess(Sinks.many().unicast().onBackpressureBuffer(), newRequest("conv-1"));

		ArgumentCaptor<RunnableConfig> config = ArgumentCaptor.forClass(RunnableConfig.class);
		verify(checkpointSaver).release(config.capture());
		assertEquals("paused", config.getValue().threadId().orElseThrow());
		verify(nodeTracingLifecycleListener).finishThread("paused");
		assertFalse(registry.findPaused("paused").isPresent());
	}

	@Test
	void stop_pausedRun_removesPausedRecord() {
		registry.savePaused(PausedRun.builder().threadId("p").conversationId("c").pausedAt(Instant.now()).build());

		graphService.stopStreamProcessing("p");

		assertFalse(registry.findPaused("p").isPresent());
	}

}
