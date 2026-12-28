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
import com.alibaba.cloud.ai.dataagent.service.graph.rewind.RewindCandidate;
import com.alibaba.cloud.ai.dataagent.service.graph.rewind.RewindChoice;
import com.alibaba.cloud.ai.dataagent.service.graph.rewind.RewindRouter;
import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.dataagent.vo.GraphNodeResponse;
import com.alibaba.cloud.ai.dataagent.workflow.node.PlannerNode;
import com.alibaba.cloud.ai.dataagent.workflow.node.QueryEnhanceNode;
import com.alibaba.cloud.ai.dataagent.workflow.node.ReportGeneratorNode;
import com.alibaba.cloud.ai.dataagent.workflow.node.SqlGenerateNode;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import io.opentelemetry.api.trace.Span;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.AGENT_ID;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.HUMAN_REVIEW_ENABLED;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.INPUT_KEY;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.IS_ONLY_NL2SQL;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.MULTI_TURN_CONTEXT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.QUERY_ENHANCE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.QUERY_ENHANCE_NODE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.REPORT_GENERATOR_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.RESULT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.USER_STEERING;
import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用真实的图和 {@link MemorySaver} 走一遍"暂停、带提示恢复、由路由回退到更早的步骤"。节点 id 用真实的，实现是假的，但像真实节点一样流式输出；路由用
 * stub。
 */
class GraphRewindFlowTest {

	private final AtomicInteger queryEnhanceRuns = new AtomicInteger();

	private final AtomicInteger plannerRuns = new AtomicInteger();

	private final AtomicInteger sqlRuns = new AtomicInteger();

	private final AtomicInteger reportRuns = new AtomicInteger();

	/** SQL 节点前几次执行一直不结束（模拟正在生成），之后正常完成 */
	private final AtomicInteger sqlBlocksRemaining = new AtomicInteger();

	private final AtomicReference<List<String>> steeringSeenByPlanner = new AtomicReference<>();

	private final List<GraphNodeResponse> events = new CopyOnWriteArrayList<>();

	private final Semaphore sqlStreaming = new Semaphore(0);

	private ExecutorService executor;

	private MemorySaver saver;

	private RewindRouter router;

	private MultiTurnContextManager multiTurn;

	private NodeTracingLifecycleListener listener;

	private DataAgentProperties properties;

	private GraphServiceImpl graphService;

	private com.alibaba.cloud.ai.dataagent.service.chat.TurnService turnService;

	/** 下一次路由选哪个节点；null 表示选当前步骤 */
	private final AtomicReference<String> routeTo = new AtomicReference<>();

	@BeforeEach
	void setUp() throws Exception {
		KeyStrategyFactory keys = () -> {
			Map<String, KeyStrategy> map = new HashMap<>();
			for (String key : Arrays.asList(INPUT_KEY, AGENT_ID, MULTI_TURN_CONTEXT, IS_ONLY_NL2SQL,
					HUMAN_REVIEW_ENABLED, USER_STEERING, QUERY_ENHANCE_NODE_OUTPUT, PLANNER_NODE_OUTPUT,
					SQL_GENERATE_OUTPUT, RESULT)) {
				map.put(key, KeyStrategy.REPLACE);
			}
			return map;
		};
		AsyncNodeAction queryEnhance = state -> {
			queryEnhanceRuns.incrementAndGet();
			return streaming(QueryEnhanceNode.class, state, "理解问题", QUERY_ENHANCE_NODE_OUTPUT, "q", false);
		};
		AsyncNodeAction planner = state -> {
			plannerRuns.incrementAndGet();
			steeringSeenByPlanner.set(StateUtil.getSteeringTexts(state));
			return streaming(PlannerNode.class, state, "计划", PLANNER_NODE_OUTPUT, "plan", false);
		};
		AsyncNodeAction sql = state -> {
			sqlRuns.incrementAndGet();
			boolean block = sqlBlocksRemaining.getAndDecrement() > 0;
			return streaming(SqlGenerateNode.class, state, "SELECT", SQL_GENERATE_OUTPUT, "SELECT 1", block);
		};
		AsyncNodeAction report = state -> {
			reportRuns.incrementAndGet();
			return streaming(ReportGeneratorNode.class, state, "报告", RESULT, "done", false);
		};
		StateGraph graph = new StateGraph("rewind-flow", keys).addNode(QUERY_ENHANCE_NODE, queryEnhance)
			.addNode(PLANNER_NODE, planner)
			.addNode(SQL_GENERATE_NODE, sql)
			.addNode(REPORT_GENERATOR_NODE, report)
			.addEdge(START, QUERY_ENHANCE_NODE)
			.addEdge(QUERY_ENHANCE_NODE, PLANNER_NODE)
			.addEdge(PLANNER_NODE, SQL_GENERATE_NODE)
			.addEdge(SQL_GENERATE_NODE, REPORT_GENERATOR_NODE)
			.addEdge(REPORT_GENERATOR_NODE, END);

		saver = MemorySaver.builder().build();
		CompileConfig compileConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.build();

		multiTurn = mock(MultiTurnContextManager.class);
		when(multiTurn.buildContext(anyString())).thenReturn("(无)");
		LangfuseService langfuse = mock(LangfuseService.class);
		when(langfuse.startLLMSpan(anyString(), any())).thenReturn(Span.getInvalid());
		router = mock(RewindRouter.class);
		when(router.decide(anyList(), anyMap(), anyList(), anyString(), any())).thenAnswer(invocation -> {
			List<RewindCandidate> candidates = invocation.getArgument(0);
			String node = routeTo.get();
			for (RewindCandidate candidate : candidates) {
				if (node != null && node.equals(candidate.getNodeId()) && !candidate.isCurrent()) {
					return new RewindChoice(candidate, "回到" + node);
				}
			}
			return new RewindChoice(candidates.get(candidates.size() - 1), "");
		});

		executor = Executors.newCachedThreadPool();
		properties = new DataAgentProperties();
		listener = mock(NodeTracingLifecycleListener.class);
		turnService = TurnServiceMocks.stub();
		graphService = new GraphServiceImpl(graph, compileConfig, saver, executor, multiTurn, langfuse, listener,
				new InMemoryRunControlRegistry(), properties, router, turnService,
				mock(com.alibaba.cloud.ai.dataagent.service.chat.SessionTitleService.class));
	}

	@AfterEach
	void tearDown() {
		executor.shutdownNow();
	}

	/** 像真实节点一样流式输出一段文字，结束后写入 key；block 为 true 时输出一段之后不再结束 */
	private CompletableFuture<Map<String, Object>> streaming(Class<? extends NodeAction> nodeClass, OverAllState state,
			String chunk, String key, String value, boolean block) {
		Flux<org.springframework.ai.chat.model.ChatResponse> source = Flux
			.just(ChatResponseUtil.createPureResponse(chunk));
		if (block) {
			source = source.concatWith(Flux.never());
		}
		Map<String, Object> result = new HashMap<>();
		result.put(key,
				FluxUtil.createStreamingGeneratorWithMessages(nodeClass, state, v -> Map.of(key, value), source));
		return CompletableFuture.completedFuture(result);
	}

	private CountDownLatch subscribe(Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink) {
		CountDownLatch done = new CountDownLatch(1);
		sink.asFlux().subscribe(sse -> {
			GraphNodeResponse data = sse.data();
			events.add(data);
			if ("SqlGenerateNode".equals(data.getNodeName()) && data.getEventType() == GraphEventType.NODE_OUTPUT) {
				sqlStreaming.release();
			}
		}, e -> done.countDown(), done::countDown);
		return done;
	}

	private String start() {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		subscribe(sink);
		GraphRequest request = GraphRequest.builder().agentId("1").conversationId("conv").query("销售额").build();
		graphService.graphStreamProcess(sink, request);
		return request.getThreadId();
	}

	private void pauseWhileSqlStreams(String threadId) throws InterruptedException {
		assertTrue(sqlStreaming.tryAcquire(5, TimeUnit.SECONDS), "SQL should be streaming");
		PauseResult result = graphService.pauseStreamProcessing(threadId);
		assertEquals(PauseResult.Status.PAUSED, result.getStatus());
		assertEquals(SQL_GENERATE_NODE, result.getRun().getInterruptedNode());
	}

	/** 恢复并等到 RESUMED 事件，返回它 */
	private GraphNodeResponse resume(String threadId, String steer) throws InterruptedException {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		int before = events.size();
		subscribe(sink);
		graphService.graphStreamProcess(sink,
				GraphRequest.builder()
					.agentId("1")
					.conversationId("conv")
					.threadId(threadId)
					.query("销售额")
					.resume(true)
					.steerText(steer)
					.build());
		awaitTrue(() -> events.subList(before, events.size())
			.stream()
			.anyMatch(e -> e.getEventType() == GraphEventType.RESUMED), "RESUMED event");
		return events.subList(before, events.size())
			.stream()
			.filter(e -> e.getEventType() == GraphEventType.RESUMED)
			.findFirst()
			.orElseThrow(() -> new AssertionError(events.toString()));
	}

	private static void awaitTrue(BooleanSupplier condition, String what) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 5000;
		while (!condition.getAsBoolean()) {
			if (System.currentTimeMillis() > deadline) {
				throw new AssertionError("timed out waiting for " + what);
			}
			Thread.sleep(20);
		}
	}

	private List<String> stepIds(String nodeName) {
		return events.stream()
			.filter(e -> nodeName.equals(e.getNodeName()) && e.getStepId() != null
					&& e.getEventType() == GraphEventType.NODE_OUTPUT)
			.map(GraphNodeResponse::getStepId)
			.distinct()
			.collect(Collectors.toList());
	}

	@Test
	@SuppressWarnings("unchecked")
	void rewindTwice_forksCleanChains_rerunsFromTargets_andKeepsAllHints() throws Exception {
		sqlBlocksRemaining.set(2);
		String first = start();
		pauseWhileSqlStreams(first);

		// 第一次：回到制定计划
		routeTo.set(PLANNER_NODE);
		String firstPlannerStep = stepIds("PlannerNode").get(0);
		java.util.Set<String> firstCheckpointIds = saver.list(RunnableConfig.builder().threadId(first).build())
			.stream()
			.map(com.alibaba.cloud.ai.graph.checkpoint.Checkpoint::getId)
			.collect(Collectors.toSet());
		GraphNodeResponse resumed = resume(first, "分两步做");
		String second = resumed.getThreadId();
		assertNotEquals(first, second, "rewinding forks into a new thread");
		verify(turnService).resumed(first, second);
		assertEquals(PLANNER_NODE, resumed.getNodeName());
		assertEquals(firstPlannerStep, resumed.getStepId(), "front end drops from the planner step on");
		assertEquals("回到" + PLANNER_NODE, resumed.getText());
		assertTrue(saver.list(RunnableConfig.builder().threadId(first).build()).isEmpty(), "old thread released");
		verify(listener).finishThread(first);
		java.util.Set<String> secondIds = saver.list(RunnableConfig.builder().threadId(second).build())
			.stream()
			.map(com.alibaba.cloud.ai.graph.checkpoint.Checkpoint::getId)
			.collect(Collectors.toSet());
		assertTrue(java.util.Collections.disjoint(firstCheckpointIds, secondIds), "copies get new ids");
		verify(multiTurn).resetPlannerOutput("conv");
		pauseWhileSqlStreams(second);

		// 第二次：在新 thread 上回到理解问题，候选里能看到干净的一条链
		routeTo.set(QUERY_ENHANCE_NODE);
		GraphNodeResponse resumedAgain = resume(second, "扣掉退款");
		ArgumentCaptor<List<RewindCandidate>> candidates = ArgumentCaptor.forClass(List.class);
		verify(router, org.mockito.Mockito.times(2)).decide(candidates.capture(), anyMap(), anyList(), anyString(),
				any());
		List<String> secondCandidates = candidates.getAllValues()
			.get(1)
			.stream()
			.map(RewindCandidate::getNodeId)
			.collect(Collectors.toList());
		assertEquals(Arrays.asList(QUERY_ENHANCE_NODE, PLANNER_NODE, SQL_GENERATE_NODE), secondCandidates);
		assertNotEquals(second, resumedAgain.getThreadId());
		verify(turnService).resumed(second, resumedAgain.getThreadId());
		assertEquals(QUERY_ENHANCE_NODE, resumedAgain.getNodeName());
		assertEquals(stepIds("QueryEnhanceNode").get(0), resumedAgain.getStepId());

		awaitTrue(() -> reportRuns.get() == 1, "the run to finish");
		assertEquals(2, queryEnhanceRuns.get());
		assertEquals(3, plannerRuns.get());
		assertEquals(3, sqlRuns.get());
		assertEquals(new ArrayList<>(Arrays.asList("分两步做", "扣掉退款")), steeringSeenByPlanner.get());
	}

	@Test
	void routerChoosesCurrentStep_keepsThreadAndRerunsOnlyTheInterruptedNode() throws Exception {
		sqlBlocksRemaining.set(1);
		String threadId = start();
		pauseWhileSqlStreams(threadId);
		String interruptedStep = stepIds("SqlGenerateNode").get(0);

		routeTo.set(null);
		GraphNodeResponse resumed = resume(threadId, "按月汇总");

		assertEquals(threadId, resumed.getThreadId());
		verify(turnService).resumed(threadId, threadId);
		assertEquals(SQL_GENERATE_NODE, resumed.getNodeName());
		assertEquals(interruptedStep, resumed.getStepId());
		awaitTrue(() -> reportRuns.get() == 1, "the run to finish");
		assertEquals(1, plannerRuns.get());
		assertEquals(2, sqlRuns.get());
		verify(multiTurn, never()).resetPlannerOutput(anyString());
	}

	@Test
	void noHint_doesNotCallTheRouter() throws Exception {
		sqlBlocksRemaining.set(1);
		String threadId = start();
		pauseWhileSqlStreams(threadId);

		GraphNodeResponse resumed = resume(threadId, null);

		assertEquals(threadId, resumed.getThreadId());
		verify(router, never()).decide(anyList(), anyMap(), anyList(), anyString(), any());
		awaitTrue(() -> reportRuns.get() == 1, "the run to finish");
		assertEquals(2, sqlRuns.get());
	}

	@Test
	void rewindDisabled_doesNotCallTheRouter() throws Exception {
		properties.getRunControl().setRewindEnabled(false);
		sqlBlocksRemaining.set(1);
		String threadId = start();
		pauseWhileSqlStreams(threadId);
		routeTo.set(PLANNER_NODE);

		GraphNodeResponse resumed = resume(threadId, "分两步做");

		assertEquals(threadId, resumed.getThreadId());
		verify(router, never()).decide(anyList(), anyMap(), anyList(), anyString(), any());
		assertEquals(1, plannerRuns.get());
	}

}
