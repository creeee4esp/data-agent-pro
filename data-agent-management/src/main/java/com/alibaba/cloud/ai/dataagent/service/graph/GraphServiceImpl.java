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

import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.enums.TurnStatus;
import com.alibaba.cloud.ai.dataagent.service.chat.SessionTitleService;
import com.alibaba.cloud.ai.dataagent.service.chat.TurnService;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpTurns;
import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.enums.GraphEventType;
import com.alibaba.cloud.ai.dataagent.enums.TextType;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.dto.GraphRequest;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.MultiTurnContextManager;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.StreamContext;
import com.alibaba.cloud.ai.dataagent.service.graph.rewind.NodeNames;
import com.alibaba.cloud.ai.dataagent.service.graph.rewind.RewindCandidate;
import com.alibaba.cloud.ai.dataagent.service.graph.rewind.RewindChoice;
import com.alibaba.cloud.ai.dataagent.service.graph.rewind.RewindPlanner;
import com.alibaba.cloud.ai.dataagent.service.graph.rewind.RewindRouter;
import com.alibaba.cloud.ai.dataagent.vo.GraphNodeResponse;
import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;

@Slf4j
@Service
public class GraphServiceImpl implements GraphService {

	/** 恢复时一次提示的最大字数 */
	static final int MAX_STEER_TEXT_CHARS = 2000;

	private final CompiledGraph compiledGraph;

	private final ExecutorService executor;

	private final BaseCheckpointSaver checkpointSaver;

	private final ConcurrentHashMap<String, StreamContext> streamContextMap = new ConcurrentHashMap<>();

	private final MultiTurnContextManager multiTurnContextManager;

	private final LangfuseService langfuseReporter;

	private final NodeTracingLifecycleListener nodeTracingLifecycleListener;

	private final RunControlRegistry runControlRegistry;

	private final DataAgentProperties properties;

	private final RewindRouter rewindRouter;

	private final TurnService turnService;

	private final SessionTitleService sessionTitleService;

	private final FollowUpTurns followUpTurns;

	public GraphServiceImpl(StateGraph stateGraph, CompileConfig compileConfig, BaseCheckpointSaver checkpointSaver,
			ExecutorService executorService, MultiTurnContextManager multiTurnContextManager,
			LangfuseService langfuseReporter, NodeTracingLifecycleListener nodeTracingLifecycleListener,
			RunControlRegistry runControlRegistry, DataAgentProperties properties, RewindRouter rewindRouter,
			TurnService turnService, SessionTitleService sessionTitleService, FollowUpTurns followUpTurns)
			throws GraphStateException {
		this.compiledGraph = stateGraph.compile(compileConfig);
		this.checkpointSaver = checkpointSaver;
		this.executor = executorService;
		this.multiTurnContextManager = multiTurnContextManager;
		this.langfuseReporter = langfuseReporter;
		this.nodeTracingLifecycleListener = nodeTracingLifecycleListener;
		this.runControlRegistry = runControlRegistry;
		this.properties = properties;
		this.rewindRouter = rewindRouter;
		this.turnService = turnService;
		this.sessionTitleService = sessionTitleService;
		this.followUpTurns = followUpTurns;
	}

	@Override
	public String nl2sql(String naturalQuery, String agentId) throws GraphRunnerException {
		RunnableConfig config = RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build();
		try {
			OverAllState state = compiledGraph
				.invoke(Map.of(IS_ONLY_NL2SQL, true, INPUT_KEY, naturalQuery, AGENT_ID, agentId), config)
				.orElseThrow();
			return state.value(SQL_GENERATE_OUTPUT, "");
		}
		finally {
			releaseCheckpoint(config);
		}
	}

	@Override
	public void graphStreamProcess(Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink, GraphRequest graphRequest) {
		if (graphRequest.isResume() && StringUtils.hasText(graphRequest.getSteerText())
				&& graphRequest.getSteerText().trim().length() > MAX_STEER_TEXT_CHARS) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
					"steerText must not exceed " + MAX_STEER_TEXT_CHARS + " characters");
		}
		boolean resuming = graphRequest.isResume() || StringUtils.hasText(graphRequest.getHumanFeedbackContent());
		if (!resuming) {
			if (!StringUtils.hasText(graphRequest.getConversationId())) {
				graphRequest.setConversationId(StringUtils.hasText(graphRequest.getThreadId())
						? graphRequest.getThreadId() : UUID.randomUUID().toString());
			}
			graphRequest.setThreadId(UUID.randomUUID().toString());
		}
		else if (!StringUtils.hasText(graphRequest.getThreadId())) {
			throw new IllegalArgumentException("Graph run ID is required when resuming a run");
		}
		if (!StringUtils.hasText(graphRequest.getConversationId())) {
			// Compatibility for existing clients: their old threadId was both the
			// conversation ID and graph run ID.
			graphRequest.setConversationId(graphRequest.getThreadId());
		}
		String threadId = graphRequest.getThreadId();
		// 创建或获取 StreamContext
		StreamContext context = streamContextMap.computeIfAbsent(threadId, k -> new StreamContext());
		context.setConversationId(graphRequest.getConversationId());
		context.setAgentId(graphRequest.getAgentId());
		context.setSink(sink);
		if (graphRequest.isResume()) {
			handleResume(graphRequest);
		}
		else if (StringUtils.hasText(graphRequest.getHumanFeedbackContent())) {
			handleHumanFeedback(graphRequest);
		}
		else {
			handleNewProcess(graphRequest);
		}
	}

	/**
	 * 停止指定 threadId 的流式处理 线程安全：使用 remove 操作确保只有一个线程能获取到 context
	 * @param threadId 线程ID
	 */
	@Override
	public void stopStreamProcessing(String threadId) {
		if (!StringUtils.hasText(threadId)) {
			return;
		}
		log.info("Stopping stream processing for threadId: {}", threadId);
		StreamContext context = streamContextMap.remove(threadId);
		if (context != null) {
			// 客户端断开，结束根 Langfuse span。必须在 discardThread 清理累加器之前，
			// 否则根 span 的 token 汇总会被提前清空。
			if (context.getSpan() != null && context.getSpan().isRecording()) {
				langfuseReporter.endSpanSuccess(context.getSpan(), threadId, context.getCollectedOutput());
			}
			context.cleanup();
			log.info("Cleaned up stream context for threadId: {}", threadId);
		}
		// 客户端断开是唯一绕过节点 after/onError 的路径：结束仍挂着的节点 span（标记为断开）
		// 并清理计数器/累加器，否则会内存泄漏，且 Langfuse 上会留下永不结束的 span。
		nodeTracingLifecycleListener.discardThread(threadId);
		// Dispose the graph subscription before releasing its checkpoint so a
		// cancelled run cannot write another checkpoint after the release.
		releaseCheckpoint(RunnableConfig.builder().threadId(threadId).build());
		// 停止一次已暂停的运行：暂停记录一并作废
		runControlRegistry.remove(threadId);
		turnService.cancelled(threadId);
	}

	@Override
	public void clientDisconnected(String threadId, Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink) {
		if (!StringUtils.hasText(threadId)) {
			return;
		}
		StreamContext context = streamContextMap.get(threadId);
		if (context == null || context.getSink() != sink) {
			log.info("Ignoring disconnect of a stale stream for threadId: {}", threadId);
			return;
		}
		stopStreamProcessing(threadId);
	}

	@Override
	public void stopStreamProcessingByConversationId(String conversationId) {
		if (!StringUtils.hasText(conversationId)) {
			return;
		}
		streamContextMap.forEach((threadId, context) -> {
			if (conversationId.equals(context.getConversationId())) {
				stopStreamProcessing(threadId);
			}
		});
	}

	private void handleNewProcess(GraphRequest graphRequest) {
		String query = graphRequest.getQuery();
		String agentId = graphRequest.getAgentId();
		String threadId = graphRequest.getThreadId();
		String conversationId = graphRequest.getConversationId();
		boolean nl2sqlOnly = graphRequest.isNl2sqlOnly();
		boolean humanReviewEnabled = graphRequest.isHumanFeedback() & !(nl2sqlOnly);
		if (!StringUtils.hasText(threadId) || !StringUtils.hasText(conversationId) || !StringUtils.hasText(agentId)
				|| !StringUtils.hasText(query)) {
			throw new IllegalArgumentException("Invalid arguments");
		}
		StreamContext context = streamContextMap.get(threadId);
		if (context == null || context.getSink() == null) {
			throw new IllegalStateException("StreamContext not found for threadId: " + threadId);
		}
		// 检查是否已经清理，如果已清理则不再启动新的流
		if (context.isCleaned()) {
			log.warn("StreamContext already cleaned for threadId: {}, skipping stream start", threadId);
			return;
		}
		// 创建轮次：先释放上一个没结束轮次的运行资源，startTurn里再把它标记为CANCELLED
		ChatTurn turn;
		try {
			releaseOpenTurn(conversationId);
			turn = turnService.startTurn(conversationId, agentId, query, threadId);
		}
		catch (RuntimeException e) {
			streamContextMap.remove(threadId, context);
			context.cleanup();
			throw e;
		}
		if (turn.getTurnNo() == 1) {
			sessionTitleService.scheduleTitleGeneration(conversationId, query);
		}
		emitTurnStarted(context, agentId, threadId, turn);
		// 开始 Langfuse 追踪
		Span span = langfuseReporter.startLLMSpan("graph-stream", graphRequest);
		context.setSpan(span);

		// 同一会话里还有暂停中的运行：用户已经开始问新问题，旧的作废（D6）
		runControlRegistry.findPausedByConversation(conversationId).ifPresent(paused -> {
			runControlRegistry.remove(paused.getThreadId());
			discardPausedRun(paused);
		});

		String multiTurnContext = multiTurnContextManager.buildContext(conversationId);
		// 轮次索引在本轮开始时定下来：之后的恢复、回退都沿用同一份
		Map<String, Object> inputs = new HashMap<>();
		inputs.put(IS_ONLY_NL2SQL, nl2sqlOnly);
		inputs.put(INPUT_KEY, query);
		inputs.put(AGENT_ID, agentId);
		inputs.put(HUMAN_REVIEW_ENABLED, humanReviewEnabled);
		inputs.put(MULTI_TURN_CONTEXT, multiTurnContext);
		inputs.put(TURN_ID, turn.getId());
		inputs.put(FOLLOW_UP_TURNS, followUpTurns.build(conversationId, graphRequest.isForceNew()));
		inputs.put(FOLLOW_UP_FORCED, graphRequest.isForceNew());
		Flux<NodeOutput> nodeOutputFlux = compiledGraph.stream(inputs,
				RunnableConfig.builder().threadId(threadId).build());
		subscribeToFlux(context, nodeOutputFlux, graphRequest, agentId, threadId);
	}

	private void handleHumanFeedback(GraphRequest graphRequest) {
		String agentId = graphRequest.getAgentId();
		String threadId = graphRequest.getThreadId();
		String conversationId = graphRequest.getConversationId();
		String feedbackContent = graphRequest.getHumanFeedbackContent();
		if (!StringUtils.hasText(threadId) || !StringUtils.hasText(conversationId) || !StringUtils.hasText(agentId)
				|| !StringUtils.hasText(feedbackContent)) {
			throw new IllegalArgumentException("Invalid arguments");
		}
		StreamContext context = streamContextMap.get(threadId);
		if (context == null || context.getSink() == null) {
			throw new IllegalStateException("StreamContext not found for threadId: " + threadId);
		}
		if (context.isCleaned()) {
			log.warn("StreamContext already cleaned for threadId: {}, skipping stream start", threadId);
			return;
		}
		// 开始 Langfuse 追踪
		Span span = langfuseReporter.startLLMSpan("graph-feedback", graphRequest);
		context.setSpan(span);

		Map<String, Object> feedbackData = Map.of("feedback", !graphRequest.isRejectedPlan(), "feedback_content",
				feedbackContent);
		// 拒绝计划后 PLANNER 会重跑，新计划覆盖本轮的 PLAN 产物，不需要额外处理多轮历史
		Map<String, Object> stateUpdate = new HashMap<>();
		stateUpdate.put(HUMAN_FEEDBACK_DATA, feedbackData);
		stateUpdate.put(MULTI_TURN_CONTEXT, multiTurnContextManager.buildContext(conversationId));

		RunnableConfig baseConfig = RunnableConfig.builder().threadId(threadId).build();
		RunnableConfig updatedConfig;
		try {
			updatedConfig = compiledGraph.updateState(baseConfig, stateUpdate);
		}
		catch (Exception e) {
			throw new IllegalStateException("Failed to update graph state for human feedback", e);
		}
		RunnableConfig resumeConfig = RunnableConfig.builder(updatedConfig)
			.addMetadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY, feedbackData)
			.build();

		turnService.resumedFromReview(threadId);
		Flux<NodeOutput> nodeOutputFlux = compiledGraph.stream(null, resumeConfig);
		subscribeToFlux(context, nodeOutputFlux, graphRequest, agentId, threadId);
	}

	@Override
	public PauseResult pauseStreamProcessing(String threadId) {
		if (!StringUtils.hasText(threadId)) {
			return PauseResult.of(PauseResult.Status.NOT_RUNNING);
		}
		RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
		if (!streamContextMap.containsKey(threadId)) {
			Optional<PausedRun> alreadyPaused = runControlRegistry.findPaused(threadId);
			if (alreadyPaused.isPresent()) {
				return PauseResult.paused(alreadyPaused.get());
			}
			boolean awaitingReview = latestCheckpoint(config).map(cp -> HUMAN_FEEDBACK_NODE.equals(cp.getNextNodeId()))
				.orElse(false);
			return PauseResult
				.of(awaitingReview ? PauseResult.Status.AWAITING_HUMAN_FEEDBACK : PauseResult.Status.NOT_RUNNING);
		}
		// 还没有任何 checkpoint 时无法从断点恢复；马上要结束或进入计划审批时也不暂停。这些情况下运行照常继续
		Optional<Checkpoint> current = latestCheckpoint(config);
		if (!current.isPresent() || StateGraph.END.equals(current.get().getNextNodeId())) {
			return PauseResult.of(PauseResult.Status.NOT_PAUSABLE);
		}
		if (HUMAN_FEEDBACK_NODE.equals(current.get().getNextNodeId())) {
			return PauseResult.of(PauseResult.Status.AWAITING_HUMAN_FEEDBACK);
		}
		// 先从 map 里移除：之后前端关闭旧 SSE 触发的 clientDisconnected 找不到 context，直接忽略，不会删掉 checkpoint
		StreamContext context = streamContextMap.remove(threadId);
		if (context == null) {
			return pauseStreamProcessing(threadId);
		}
		context.disposeRun();

		Optional<Checkpoint> checkpoint = latestCheckpoint(config);
		String nextNode = checkpoint.map(Checkpoint::getNextNodeId).orElse(null);
		if (nextNode == null || StateGraph.END.equals(nextNode) || HUMAN_FEEDBACK_NODE.equals(nextNode)) {
			// 取消订阅的同时运行刚好跑完或进入计划审批，已经无法正常收尾：按停止处理（极少发生）
			log.info("Run {} reached {} while pausing; treating the pause as a stop", threadId, nextNode);
			streamContextMap.put(threadId, context);
			stopStreamProcessing(threadId);
			return PauseResult.of(PauseResult.Status.NOT_PAUSABLE);
		}

		PausedRun run = buildPausedRun(threadId, context, nextNode);
		runControlRegistry.savePaused(run);
		turnService.paused(threadId);
		log.info("Paused run {} before node {} (partial step: {})", threadId, nextNode, run.getInterruptedStepId());

		if (context.getSpan() != null) {
			langfuseReporter.endSpanPaused(context.getSpan(), threadId, context.getCollectedOutput());
		}
		nodeTracingLifecycleListener.interruptThread(threadId);

		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = context.getSink();
		if (sink != null && sink.currentSubscriberCount() > 0) {
			sink.tryEmitNext(ServerSentEvent
				.builder(GraphNodeResponse.builder()
					.agentId(run.getAgentId())
					.threadId(threadId)
					.eventType(GraphEventType.PAUSED)
					.nodeName(nextNode)
					.stepId(run.getInterruptedStepId())
					.attempt(run.getInterruptedAttempt())
					.textType(TextType.TEXT)
					.build())
				.build());
			sink.tryEmitNext(ServerSentEvent.builder(GraphNodeResponse.complete(run.getAgentId(), threadId))
				.event(STREAM_EVENT_COMPLETE)
				.build());
		}
		context.cleanup();
		return PauseResult.paused(run);
	}

	private PausedRun buildPausedRun(String threadId, StreamContext context, String nextNode) {
		String stepId = null;
		Integer attempt = null;
		Map<String, Integer> attempts;
		int stepSequence;
		synchronized (context) {
			// 流式输出里的节点名是类名（SqlGenerateNode），checkpoint 里是节点 id（SQL_GENERATE_NODE）
			if (context.getActiveNode() != null && context.getActiveNode().equals(NodeNames.className(nextNode))) {
				stepId = context.getActiveStepId();
				attempt = context.getActiveAttempt();
			}
			attempts = new HashMap<>(context.getNodeAttempts());
			stepSequence = context.getStepSequence();
		}
		return PausedRun.builder()
			.threadId(threadId)
			.conversationId(context.getConversationId())
			.agentId(context.getAgentId())
			.pausedAt(Instant.now())
			.interruptedNode(nextNode)
			.interruptedStepId(stepId)
			.interruptedAttempt(attempt)
			.stepSequence(stepSequence)
			.nodeAttempts(attempts)
			.steps(context.copySteps())
			.build();
	}

	/**
	 * 恢复暂停的运行。路由是一次阻塞的模型调用，所以整个恢复放在 executor 上执行，不占 WebFlux 线程。
	 */
	private void handleResume(GraphRequest graphRequest) {
		String threadId = graphRequest.getThreadId();
		StreamContext context = streamContextMap.get(threadId);
		if (context == null || context.getSink() == null) {
			throw new IllegalStateException("StreamContext not found for threadId: " + threadId);
		}
		CompletableFuture.runAsync(() -> {
			try {
				resume(graphRequest, context);
			}
			catch (Exception e) {
				handleStreamError(graphRequest, e);
			}
		}, executor);
	}

	private void resume(GraphRequest graphRequest, StreamContext context) throws Exception {
		String threadId = graphRequest.getThreadId();
		RunnableConfig baseConfig = RunnableConfig.builder().threadId(threadId).build();
		Optional<PausedRun> found = runControlRegistry.findPaused(threadId);
		Optional<Checkpoint> latest = found.isPresent() ? latestCheckpoint(baseConfig) : Optional.empty();
		if (!found.isPresent() || !latest.isPresent()) {
			log.info("No paused run to resume for threadId: {}", threadId);
			runControlRegistry.remove(threadId);
			emitPauseExpired(graphRequest, context);
			return;
		}
		PausedRun run = found.get();
		String conversationId = run.getConversationId();
		graphRequest.setConversationId(conversationId);
		context.setConversationId(conversationId);
		Span span = langfuseReporter.startLLMSpan("graph-resume", graphRequest);
		context.setSpan(span);

		String steer = StringUtils.hasText(graphRequest.getSteerText()) ? graphRequest.getSteerText().trim() : null;
		Map<String, Object> latestState = latest.get().getState();
		List<Checkpoint> chain = chronologicalChain(baseConfig, latest.get());
		List<RewindCandidate> candidates = RewindPlanner.plan(chain, run.getInterruptedStepId(), run.getSteps());
		RewindCandidate current = candidates.get(candidates.size() - 1);
		RewindChoice choice = steer != null && properties.getRunControl().isRewindEnabled() && candidates.size() > 1
				? rewindRouter.decide(candidates, latestState, steeringTexts(latestState.get(USER_STEERING)), steer,
						span)
				: new RewindChoice(current, "");
		RewindCandidate target = choice.getCandidate();

		List<Map<String, Object>> steering = steer == null ? null
				: appendSteering(latestState.get(USER_STEERING), steer, run.getInterruptedNode(), target.getNodeId());
		if (steer != null) {
			Object turnId = latestState.get(TURN_ID);
			turnService.recordSteering(turnId == null ? null : turnId.toString(), steering);
		}
		// 回退到 PLANNER 或更早时，PLANNER 重跑会覆盖 PLAN 产物并清掉旧的步骤产物，不需要额外处理多轮历史

		RunnableConfig resumeConfig;
		if (target.isCurrent()) {
			Map<String, Object> stateUpdate = new HashMap<>();
			if (steering != null) {
				stateUpdate.put(USER_STEERING, steering);
			}
			// 带上最新 checkpoint 的 id：原地替换最新的那个，不在历史里留下重复的 checkpoint（回退时按历史对齐步骤）
			resumeConfig = compiledGraph.updateState(
					RunnableConfig.builder(baseConfig).checkPointId(latest.get().getId()).build(), stateUpdate);
			langfuseReporter.markResume(span, target.getNodeId(), null, threadId);
		}
		else {
			String forkedThreadId = UUID.randomUUID().toString();
			resumeConfig = fork(chain, target.getCheckpointIndex(), forkedThreadId, steering);
			// 旧 thread 不再使用：删除它的 checkpoint，清理 Langfuse 侧的计数器
			releaseCheckpoint(baseConfig);
			nodeTracingLifecycleListener.finishThread(threadId);
			LangfuseService.moveRootSpan(threadId, forkedThreadId);
			streamContextMap.remove(threadId, context);
			graphRequest.setThreadId(forkedThreadId);
			streamContextMap.put(forkedThreadId, context);
			langfuseReporter.markResume(span, target.getNodeId(), threadId, forkedThreadId);
			log.info("Rewinding run {} to {} as {}", threadId, target.getLabel(), forkedThreadId);
		}
		runControlRegistry.remove(threadId);
		// threadId 是旧值；回退分叉后 graphRequest 里已经是新的 threadId，不分叉时两者相同
		turnService.resumed(threadId, graphRequest.getThreadId());
		context.restoreSteps(run.getStepSequence(), run.getNodeAttempts(), run.getSteps(), target.getDropFromStepId());

		String resumedThreadId = graphRequest.getThreadId();
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = context.getSink();
		if (sink != null) {
			sink.tryEmitNext(ServerSentEvent
				.builder(GraphNodeResponse.builder()
					.agentId(graphRequest.getAgentId())
					.threadId(resumedThreadId)
					.eventType(GraphEventType.RESUMED)
					.nodeName(target.getNodeId())
					.stepId(target.getDropFromStepId())
					.text(choice.getReason())
					.textType(TextType.TEXT)
					.build())
				.build());
		}
		log.info("Resuming run {} from node {} (steering: {})", resumedThreadId, target.getNodeId(), steer != null);
		Flux<NodeOutput> nodeOutputFlux = compiledGraph.stream(null, resumeConfig);
		subscribeToFlux(context, nodeOutputFlux, graphRequest, graphRequest.getAgentId(), resumedThreadId);
	}

	/** 这个 thread 的 checkpoint，按时间顺序（saver 返回的是新的在前）。拿不到历史时只用最新的那个。 */
	private List<Checkpoint> chronologicalChain(RunnableConfig config, Checkpoint latest) {
		List<Checkpoint> chain = new ArrayList<>();
		try {
			Collection<Checkpoint> history = checkpointSaver.list(config);
			if (history != null) {
				chain.addAll(history);
			}
		}
		catch (Exception e) {
			log.warn("Unable to list checkpoints for threadId: {}", config.threadId().orElse("unknown"), e);
		}
		if (chain.isEmpty()) {
			return Collections.singletonList(latest);
		}
		Collections.reverse(chain);
		return chain;
	}

	/**
	 * 分叉回退：把 {@code chain[0..targetIndex]} 复制到新 thread（新 id，内容不变），最后一个写入合并后的提示。不在原 thread
	 * 上原地覆盖，因为那样旧分支的 checkpoint 会留在历史中间，之后再回退时分不清哪些属于当前这条链。
	 * @return 指向最后一个复制品的 config，用于 {@code stream(null, config)}
	 */
	private RunnableConfig fork(List<Checkpoint> chain, int targetIndex, String forkedThreadId,
			List<Map<String, Object>> steering) throws Exception {
		RunnableConfig config = RunnableConfig.builder().threadId(forkedThreadId).build();
		RunnableConfig last = config;
		for (int i = 0; i <= targetIndex; i++) {
			Checkpoint source = chain.get(i);
			Map<String, Object> state = new HashMap<>(source.getState());
			if (i == targetIndex && steering != null) {
				state.put(USER_STEERING, steering);
			}
			Checkpoint copy = Checkpoint.builder()
				.id(UUID.randomUUID().toString())
				.nodeId(source.getNodeId())
				.nextNodeId(source.getNextNodeId())
				.state(state)
				.build();
			last = checkpointSaver.put(config, copy);
		}
		return last;
	}

	private static List<String> steeringTexts(Object existing) {
		List<String> texts = new ArrayList<>();
		if (existing instanceof List) {
			for (Object item : (List<?>) existing) {
				if (item instanceof Map && ((Map<?, ?>) item).get("text") != null) {
					texts.add(((Map<?, ?>) item).get("text").toString());
				}
			}
		}
		return texts;
	}

	/**
	 * 在已有提示后面追加一条。旧值来自 checkpoint，只读取 List<Map> 形式的条目。{@code rewoundTo}
	 * 是回退路由选中的重做起点，后台整理知识时用来判断这条补充改变了什么
	 */
	private static List<Map<String, Object>> appendSteering(Object existing, String text, String atNode,
			String rewoundTo) {
		List<Map<String, Object>> steering = new ArrayList<>();
		if (existing instanceof List) {
			for (Object item : (List<?>) existing) {
				if (item instanceof Map) {
					steering.add(new HashMap<>(castMap((Map<?, ?>) item)));
				}
			}
		}
		Map<String, Object> entry = new HashMap<>();
		entry.put("seq", steering.size() + 1);
		entry.put("text", text);
		entry.put("atNode", atNode);
		if (rewoundTo != null) {
			entry.put("rewoundTo", rewoundTo);
		}
		entry.put("time", Instant.now().toString());
		steering.add(entry);
		return steering;
	}

	private static Map<String, Object> castMap(Map<?, ?> map) {
		Map<String, Object> result = new HashMap<>();
		map.forEach((k, v) -> result.put(String.valueOf(k), v));
		return result;
	}

	private void emitPauseExpired(GraphRequest request, StreamContext context) {
		streamContextMap.remove(request.getThreadId(), context);
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = context.getSink();
		if (sink != null) {
			sink.tryEmitNext(ServerSentEvent
				.builder(GraphNodeResponse.builder()
					.agentId(request.getAgentId())
					.threadId(request.getThreadId())
					.eventType(GraphEventType.PAUSE_EXPIRED)
					.textType(TextType.TEXT)
					.build())
				.build());
			sink.tryEmitNext(
					ServerSentEvent.builder(GraphNodeResponse.complete(request.getAgentId(), request.getThreadId()))
						.event(STREAM_EVENT_COMPLETE)
						.build());
		}
		context.cleanup();
	}

	/**
	 * 作废超时没人恢复的暂停（D5）：删除 checkpoint、丢掉这一轮的多轮记忆、清理 Langfuse 侧的计数器。
	 */
	@Scheduled(fixedDelayString = "${spring.ai.alibaba.data-agent.run-control.cleanup-interval-ms:60000}")
	public void cleanupExpiredPausedRuns() {
		Instant cutoff = Instant.now().minus(properties.getRunControl().getPauseTimeout());
		for (PausedRun run : runControlRegistry.removeExpired(cutoff)) {
			log.info("Paused run {} expired; discarding its checkpoint", run.getThreadId());
			turnService.expired(run.getThreadId());
			discardPausedRun(run);
		}
	}

	private void discardPausedRun(PausedRun run) {
		releaseCheckpoint(RunnableConfig.builder().threadId(run.getThreadId()).build());
		nodeTracingLifecycleListener.finishThread(run.getThreadId());
	}

	private Optional<Checkpoint> latestCheckpoint(RunnableConfig config) {
		try {
			Optional<Checkpoint> checkpoint = checkpointSaver.get(config);
			return checkpoint == null ? Optional.empty() : checkpoint;
		}
		catch (Exception e) {
			log.warn("Unable to inspect checkpoint for threadId: {}", config.threadId().orElse("unknown"), e);
			return Optional.empty();
		}
	}

	/**
	 * 订阅 Flux 并原子性地设置 Disposable 线程安全：使用 synchronized 确保 Disposable 设置的原子性
	 * @param context 流式处理上下文
	 * @param nodeOutputFlux 节点输出流
	 * @param graphRequest 图请求
	 * @param agentId 代理ID
	 * @param threadId 线程ID
	 */
	private void subscribeToFlux(StreamContext context, Flux<NodeOutput> nodeOutputFlux, GraphRequest graphRequest,
			String agentId, String threadId) {
		CompletableFuture.runAsync(() -> {
			// 在订阅之前检查上下文是否仍然有效
			if (context.isCleaned()) {
				log.debug("StreamContext cleaned before subscription for threadId: {}", threadId);
				return;
			}
			Disposable disposable = nodeOutputFlux.subscribe(output -> handleNodeOutput(graphRequest, output),
					error -> handleStreamError(graphRequest, error), () -> handleStreamComplete(graphRequest));
			// 原子性地设置 Disposable，如果已经清理则立即释放
			synchronized (context) {
				if (context.isCleaned() || context.isRunDisposed()) {
					// 如果已经清理，立即释放刚创建的 Disposable
					if (disposable != null && !disposable.isDisposed()) {
						disposable.dispose();
					}
				}
				else {
					// 只有在未清理的情况下才设置 Disposable
					context.setDisposable(disposable);
				}
			}
		}, executor);
	}

	/**
	 * 处理流式错误 线程安全：使用 remove 操作确保只有一个线程能获取到 context
	 */
	private void handleStreamError(GraphRequest request, Throwable error) {
		String agentId = request.getAgentId();
		String threadId = request.getThreadId();
		log.error("Error in stream processing for threadId: {}: ", threadId, error);
		StreamContext context = streamContextMap.remove(threadId);
		turnService.failed(threadId);
		releaseCheckpoint(RunnableConfig.builder().threadId(threadId).build());
		if (context != null && !context.isCleaned()) {
			// 结束 Langfuse span（失败）。先结束根 span 取走 token 汇总，再清理 listener 侧残留。
			if (context.getSpan() != null) {
				langfuseReporter.endSpanError(context.getSpan(), threadId,
						error instanceof Exception ? (Exception) error : new RuntimeException(error));
			}
			// 清理 listener 侧的 attempt 计数器与仍挂着的节点 span，避免无界增长。
			nodeTracingLifecycleListener.finishThread(threadId);
			if (context.getSink() != null && context.getSink().currentSubscriberCount() > 0) {
				context.getSink()
					.tryEmitNext(ServerSentEvent
						.builder(GraphNodeResponse.error(agentId, threadId,
								"Error in stream processing: " + error.getMessage()))
						.event(STREAM_EVENT_ERROR)
						.build());
				context.getSink().tryEmitComplete();
			}
			// 清理资源（cleanup 内部已经保证只执行一次）
			context.cleanup();
		}
	}

	/**
	 * 处理流式完成 线程安全：使用 remove 操作确保只有一个线程能获取到 context
	 */
	private void handleStreamComplete(GraphRequest request) {
		String agentId = request.getAgentId();
		String threadId = request.getThreadId();
		log.info("Stream processing completed successfully for threadId: {}", threadId);
		RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
		boolean awaitingHumanFeedback = isAwaitingHumanFeedback(request, config);
		if (!awaitingHumanFeedback) {
			releaseCheckpoint(config);
		}
		StreamContext context = streamContextMap.remove(threadId);
		if (awaitingHumanFeedback) {
			turnService.waitingReview(threadId);
		}
		else {
			turnService.completed(threadId, traceIdOf(context));
			multiTurnContextManager.finishTurn(request.getConversationId());
		}
		if (context != null && !context.isCleaned()) {
			// 结束 Langfuse span（成功）。必须在清理节点级 accumulator 之前，否则根 span 拿不到 token 汇总。
			if (context.getSpan() != null) {
				langfuseReporter.endSpanSuccess(context.getSpan(), threadId, context.getCollectedOutput());
			}
			// 正常终止（非等待人工反馈）时清理 listener 侧的 attempt 计数器残留，避免无界增长。
			// 等待人工反馈时保留计数器，让反馈恢复后的 attempt 能接着上一轮递增。
			if (!awaitingHumanFeedback) {
				nodeTracingLifecycleListener.finishThread(threadId);
			}
			if (context.getSink() != null && context.getSink().currentSubscriberCount() > 0) {
				if (awaitingHumanFeedback) {
					context.getSink()
						.tryEmitNext(ServerSentEvent
							.builder(GraphNodeResponse.builder()
								.agentId(agentId)
								.threadId(threadId)
								.eventType(GraphEventType.HUMAN_FEEDBACK_REQUIRED)
								.textType(TextType.TEXT)
								.build())
							.build());
				}
				if (StringUtils.hasText(context.getFinalAnswer())) {
					context.getSink()
						.tryEmitNext(ServerSentEvent
							.builder(GraphNodeResponse.finalAnswer(agentId, threadId, context.getFinalAnswer()))
							.build());
				}
				context.getSink()
					.tryEmitNext(ServerSentEvent.builder(GraphNodeResponse.complete(agentId, threadId))
						.event(STREAM_EVENT_COMPLETE)
						.build());
				context.getSink().tryEmitComplete();
			}
			context.cleanup();
		}
	}

	/**
	 * 处理节点输出
	 */
	private void handleNodeOutput(GraphRequest request, NodeOutput output) {
		log.debug("Received output: {}", output.getClass().getSimpleName());
		StreamContext context = streamContextMap.get(request.getThreadId());
		if (context != null) {
			output.state()
				.value(FINAL_ANSWER)
				.map(Object::toString)
				.filter(StringUtils::hasText)
				.ifPresent(context::setFinalAnswer);
		}
		if (output instanceof StreamingOutput streamingOutput) {
			handleStreamNodeOutput(request, streamingOutput);
		}
	}

	private void handleStreamNodeOutput(GraphRequest request, StreamingOutput output) {
		String threadId = request.getThreadId();
		StreamContext context = streamContextMap.get(threadId);
		// 检查是否已经停止处理
		if (context == null || context.getSink() == null) {
			log.debug("Stream processing already stopped for threadId: {}, skipping output", threadId);
			return;
		}
		String node = output.node();
		String chunk = output.chunk();
		log.debug("Received Stream output: {}", chunk);

		if (chunk == null || chunk.isEmpty()) {
			return;
		}

		// 如果是文本标记符号，则更新文本类型
		TextType originType = context.getTextType();
		TextType textType;
		boolean isTypeSign = false;
		if (originType == null) {
			textType = TextType.getTypeByStratSign(chunk);
			if (textType != TextType.TEXT) {
				isTypeSign = true;
			}
			context.setTextType(textType);
		}
		else {
			textType = TextType.getType(originType, chunk);
			if (textType != originType) {
				isTypeSign = true;
			}
			context.setTextType(textType);
		}
		// 文本标记符号不返回给前端
		if (!isTypeSign) {
			context.appendOutput(chunk);
			StreamContext.StepIdentity stepIdentity = context.resolveStep(node);
			GraphNodeResponse response = GraphNodeResponse.builder()
				.agentId(request.getAgentId())
				.threadId(threadId)
				.stepId(stepIdentity.stepId())
				.attempt(stepIdentity.attempt())
				.nodeName(node)
				.text(chunk)
				.textType(textType)
				.build();
			// 检查发送是否成功，如果失败说明客户端已断开
			Sinks.EmitResult result = context.getSink().tryEmitNext(ServerSentEvent.builder(response).build());
			if (result.isFailure()) {
				log.warn("Failed to emit data to sink for threadId: {}, result: {}. Stopping stream processing.",
						threadId, result);
				// 如果发送失败，停止处理
				stopStreamProcessing(threadId);
			}
		}
	}

	private boolean isAwaitingHumanFeedback(GraphRequest request, RunnableConfig config) {
		if (!request.isHumanFeedback()) {
			return false;
		}
		try {
			return checkpointSaver.get(config)
				.map(checkpoint -> HUMAN_FEEDBACK_NODE.equals(checkpoint.getNextNodeId()))
				.orElse(false);
		}
		catch (Exception e) {
			log.warn("Unable to inspect checkpoint for threadId: {}", request.getThreadId(), e);
			return false;
		}
	}

	private void releaseCheckpoint(RunnableConfig config) {
		try {
			checkpointSaver.release(config);
		}
		catch (Exception e) {
			log.warn("Unable to release checkpoint for threadId: {}", config.threadId().orElse("unknown"), e);
		}
	}

	/**
	 * 新问题到来时，释放上一个没结束轮次占着的运行资源。PAUSED 的由下面按暂停记录作废（discardPausedRun），这里不重复处理。
	 */
	private void releaseOpenTurn(String conversationId) {
		ChatTurn open = turnService.findOpenTurn(conversationId);
		if (open == null || open.getThreadId() == null) {
			return;
		}
		if (TurnStatus.RUNNING.name().equals(open.getStatus())) {
			stopStreamProcessing(open.getThreadId());
		}
		else if (TurnStatus.WAITING_REVIEW.name().equals(open.getStatus())) {
			releaseCheckpoint(RunnableConfig.builder().threadId(open.getThreadId()).build());
			nodeTracingLifecycleListener.finishThread(open.getThreadId());
		}
	}

	private void emitTurnStarted(StreamContext context, String agentId, String threadId, ChatTurn turn) {
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = context.getSink();
		if (sink != null) {
			sink.tryEmitNext(ServerSentEvent
				.builder(GraphNodeResponse.builder()
					.agentId(agentId)
					.threadId(threadId)
					.eventType(GraphEventType.TURN_STARTED)
					.turnId(turn.getId())
					.turnNo(turn.getTurnNo())
					.textType(TextType.TEXT)
					.build())
				.build());
		}
	}

	/** 这一段运行的根 span 所在的 trace。Langfuse 关闭时 span 无效，返回 null。 */
	private static String traceIdOf(StreamContext context) {
		if (context == null || context.getSpan() == null) {
			return null;
		}
		SpanContext spanContext = context.getSpan().getSpanContext();
		return spanContext != null && spanContext.isValid() ? spanContext.getTraceId() : null;
	}

}
