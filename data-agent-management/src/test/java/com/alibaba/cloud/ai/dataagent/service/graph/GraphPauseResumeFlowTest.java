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
import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.dataagent.vo.GraphNodeResponse;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import io.opentelemetry.api.trace.Span;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.codec.ServerSentEvent;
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

import static com.alibaba.cloud.ai.dataagent.constant.Constant.AGENT_ID;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.HUMAN_REVIEW_ENABLED;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.INPUT_KEY;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.IS_ONLY_NL2SQL;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.MULTI_TURN_CONTEXT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.USER_STEERING;
import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 用真实的图和 {@link MemorySaver} 走一遍"运行中暂停、写提示、继续"：被打断的节点重跑，之前的节点不重跑，提示累加，计数不因暂停增加。
 */
class GraphPauseResumeFlowTest {

	private static final String NODE_A = "A";

	private static final String NODE_B = "B";

	private static final String NODE_C = "C";

	private static final String COUNT = "count";

	private final AtomicInteger aRuns = new AtomicInteger();

	private final AtomicInteger bRuns = new AtomicInteger();

	private final AtomicInteger cRuns = new AtomicInteger();

	/** B 每开始一次就放一个许可，测试据此知道 B 正在执行 */
	private final Semaphore bStarted = new Semaphore(0);

	/** B 第几次执行才真正完成；之前的执行一直挂着，模拟正在调用大模型 */
	private static final int B_COMPLETES_ON_RUN = 3;

	private final AtomicReference<List<String>> steeringSeenByB = new AtomicReference<>();

	private final AtomicReference<Integer> countSeenByC = new AtomicReference<>();

	private ExecutorService executor;

	private InMemoryRunControlRegistry registry;

	private GraphServiceImpl graphService;

	@BeforeEach
	void setUp() throws Exception {
		KeyStrategyFactory keys = () -> {
			Map<String, KeyStrategy> map = new HashMap<>();
			for (String key : Arrays.asList(INPUT_KEY, AGENT_ID, MULTI_TURN_CONTEXT, IS_ONLY_NL2SQL,
					HUMAN_REVIEW_ENABLED, USER_STEERING, COUNT, "a")) {
				map.put(key, KeyStrategy.REPLACE);
			}
			return map;
		};
		AsyncNodeAction nodeA = state -> {
			aRuns.incrementAndGet();
			return CompletableFuture.completedFuture(Map.of("a", "done"));
		};
		AsyncNodeAction nodeB = this::runB;
		AsyncNodeAction nodeC = state -> {
			cRuns.incrementAndGet();
			countSeenByC.set(state.value(COUNT, 0));
			return CompletableFuture.completedFuture(Map.of());
		};
		StateGraph graph = new StateGraph("pause-flow", keys).addNode(NODE_A, nodeA)
			.addNode(NODE_B, nodeB)
			.addNode(NODE_C, nodeC)
			.addEdge(START, NODE_A)
			.addEdge(NODE_A, NODE_B)
			.addEdge(NODE_B, NODE_C)
			.addEdge(NODE_C, END);

		MemorySaver saver = MemorySaver.builder().build();
		CompileConfig compileConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.build();

		MultiTurnContextManager multiTurn = mock(MultiTurnContextManager.class);
		when(multiTurn.buildContext(anyString())).thenReturn("(无)");
		LangfuseService langfuse = mock(LangfuseService.class);
		when(langfuse.startLLMSpan(anyString(), any())).thenReturn(Span.getInvalid());

		executor = Executors.newCachedThreadPool();
		registry = new InMemoryRunControlRegistry();
		graphService = new GraphServiceImpl(graph, compileConfig, saver, executor, multiTurn, langfuse,
				mock(NodeTracingLifecycleListener.class), registry, new DataAgentProperties(),
				mock(com.alibaba.cloud.ai.dataagent.service.graph.rewind.RewindRouter.class), TurnServiceMocks.stub(),
				mock(com.alibaba.cloud.ai.dataagent.service.chat.SessionTitleService.class),
				mock(com.alibaba.cloud.ai.dataagent.service.followup.FollowUpCandidates.class));
	}

	@AfterEach
	void tearDown() {
		executor.shutdownNow();
	}

	private CompletableFuture<Map<String, Object>> runB(OverAllState state) {
		int run = bRuns.incrementAndGet();
		bStarted.release();
		if (run < B_COMPLETES_ON_RUN) {
			return new CompletableFuture<>();
		}
		steeringSeenByB.set(StateUtil.getSteeringTexts(state));
		return CompletableFuture.completedFuture(Map.of(COUNT, state.value(COUNT, 0) + 1));
	}

	private static List<GraphNodeResponse> subscribe(Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink,
			CountDownLatch completed) {
		List<GraphNodeResponse> events = new CopyOnWriteArrayList<>();
		sink.asFlux().subscribe(sse -> events.add(sse.data()), e -> completed.countDown(), completed::countDown);
		return events;
	}

	private void pauseWhileBRuns(String threadId) throws InterruptedException {
		assertTrue(bStarted.tryAcquire(5, TimeUnit.SECONDS), "B should be running");
		PauseResult result = graphService.pauseStreamProcessing(threadId);
		assertEquals(PauseResult.Status.PAUSED, result.getStatus());
		assertEquals(NODE_B, result.getRun().getInterruptedNode());
	}

	private List<GraphNodeResponse> resume(String threadId, String steer, CountDownLatch completed) {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = Sinks.many().unicast().onBackpressureBuffer();
		List<GraphNodeResponse> events = subscribe(sink, completed);
		graphService.graphStreamProcess(sink,
				GraphRequest.builder()
					.agentId("1")
					.conversationId("conv")
					.threadId(threadId)
					.query("q")
					.resume(true)
					.steerText(steer)
					.build());
		return events;
	}

	@Test
	void pauseTwiceThenFinish_rerunsOnlyInterruptedNodeWithAccumulatedSteering() throws Exception {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> first = Sinks.many().unicast().onBackpressureBuffer();
		CountDownLatch firstDone = new CountDownLatch(1);
		List<GraphNodeResponse> firstEvents = subscribe(first, firstDone);
		GraphRequest request = GraphRequest.builder().agentId("1").conversationId("conv").query("q").build();
		graphService.graphStreamProcess(first, request);
		String threadId = request.getThreadId();

		pauseWhileBRuns(threadId);
		assertTrue(firstDone.await(5, TimeUnit.SECONDS));
		assertTrue(firstEvents.stream().anyMatch(e -> e.getEventType() == GraphEventType.PAUSED));

		CountDownLatch secondDone = new CountDownLatch(1);
		resume(threadId, "hint1", secondDone);
		pauseWhileBRuns(threadId);
		assertTrue(secondDone.await(5, TimeUnit.SECONDS));

		CountDownLatch thirdDone = new CountDownLatch(1);
		List<GraphNodeResponse> thirdEvents = resume(threadId, "hint2", thirdDone);
		assertTrue(thirdDone.await(5, TimeUnit.SECONDS));

		assertTrue(thirdEvents.stream().anyMatch(GraphNodeResponse::isComplete), thirdEvents.toString());
		assertEquals(1, aRuns.get(), "nodes finished before the pause must not rerun");
		assertEquals(3, bRuns.get(), "the interrupted node reruns on every resume");
		assertEquals(1, cRuns.get());
		assertEquals(new ArrayList<>(Arrays.asList("hint1", "hint2")), steeringSeenByB.get());
		assertEquals(1, countSeenByC.get(), "interrupted runs must not count");
		assertTrue(registry.findPaused(threadId).isEmpty());
	}

}
