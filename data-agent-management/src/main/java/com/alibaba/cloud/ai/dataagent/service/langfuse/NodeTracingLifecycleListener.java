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
package com.alibaba.cloud.ai.dataagent.service.langfuse;

import com.alibaba.cloud.ai.dataagent.config.OpenTelemetryConfig;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal;
import com.alibaba.cloud.ai.dataagent.service.run.NodeRecording;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties.UsageMode;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * @author suke
 * @version 1.0
 * @date 2026-08-08 13:37
 * @description 为图中每个节点的每一次执行（含重试）创建独立 Langfuse 子 span，记录输入/输出/token/成败状态
 */
@Slf4j
@Component
public class NodeTracingLifecycleListener implements GraphLifecycleListener {

	public static final Object REACTOR_CONTEXT_KEY = new Object();

	private static final ContextKey<NodeIdentity> CURRENT_NODE = ContextKey.named("data-agent-node");

	private static final AttributeKey<String> INPUT_VALUE = AttributeKey.stringKey("input.value");

	private static final AttributeKey<String> OUTPUT_VALUE = AttributeKey.stringKey("output.value");

	private static final AttributeKey<String> ATTR_NODE_ID = AttributeKey.stringKey("data_agent.node_id");

	private static final AttributeKey<Long> ATTR_NODE_ATTEMPT = AttributeKey.longKey("data_agent.node_attempt");

	private static final AttributeKey<Long> GEN_AI_PROMPT_TOKENS = AttributeKey.longKey("gen_ai.usage.prompt_tokens");

	private static final AttributeKey<Long> GEN_AI_COMPLETION_TOKENS = AttributeKey
		.longKey("gen_ai.usage.completion_tokens");

	private static final AttributeKey<Long> GEN_AI_TOTAL_TOKENS = AttributeKey.longKey("gen_ai.usage.total_tokens");

	/**
	 * Langfuse v4 识别此属性把 span 归类为 observation 类型（{@code ObservationTypeMapper}）。 取值
	 * {@code generation} 时该 span 被视为 LLM 生成，token 用量会作为 Usage 徽章上浮到 span 头部（否则只藏在
	 * metadata 里）。仅对确有 token 的节点标记，无 LLM 调用的节点保持普通 span。
	 */
	private static final AttributeKey<String> LANGFUSE_OBSERVATION_TYPE = AttributeKey
		.stringKey("langfuse.observation.type");

	private static final String OBSERVATION_TYPE_GENERATION = "generation";

	/** 单个 attribute 值的上限，避免超长 SQL/schema 把 span 撑爆 */
	private static final int MAX_ATTRIBUTE_CHARS = 8_000;

	private final Tracer tracer;

	private final LangfuseService langfuseService;

	private final boolean associateModelCalls;

	/** 每个 threadId 下未结束的节点 span 栈；用 Deque 为未来的并行/子图场景兜底 */
	private final Map<String, Deque<ActiveNode>> activeNodes = new ConcurrentHashMap<>();

	/** 重试计数器，key 为 {@code threadId#nodeId} */
	private final Map<String, AtomicInteger> attemptCounters = new ConcurrentHashMap<>();

	public NodeTracingLifecycleListener(Tracer langfuseTracer, LangfuseService langfuseService) {
		this(langfuseTracer, langfuseService, false);
	}

	@Autowired
	public NodeTracingLifecycleListener(Tracer langfuseTracer, LangfuseService langfuseService,
			DataAgentProperties properties, OpenTelemetryConfig telemetry) {
		this(langfuseTracer, langfuseService, properties.getModelObservability().isEnabled() && telemetry.isEnabled());
	}

	private NodeTracingLifecycleListener(Tracer tracer, LangfuseService langfuseService, boolean associateModelCalls) {
		this.tracer = tracer;
		this.langfuseService = langfuseService;
		this.associateModelCalls = associateModelCalls;
	}

	private RunJournal journal;

	@Autowired
	public void configureJournal(RunJournal journal) {
		this.journal = journal.enabled() ? journal : null;
	}

	public boolean isModelAssociationEnabled() {
		return associateModelCalls;
	}

	public static Context currentNodeContext() {
		Context current = Context.current();
		NodeIdentity node = nodeIdentity(current);
		return node != null && node.span().isRecording() ? current : null;
	}

	public record NodeIdentity(String nodeId, int attempt, Span span, NodeUsageSummary usage, String runId) {
	}

	public static NodeIdentity nodeIdentity(Context context) {
		return context.get(CURRENT_NODE);
	}

	private record ActiveNode(String nodeId, int attempt, Span span, Map<String, Object> outputSnapshot, Context parent,
			AtomicBoolean streaming, AtomicBoolean subscribed, NodeUsageSummary usage, String runId) {

		Context context() {
			var identity = new NodeIdentity(nodeId, attempt, span, usage, runId);
			return ModelCallSource.AGENT_RUNTIME.attach(parent.with(span).with(CURRENT_NODE, identity));
		}

	}

	@Override
	public void before(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
		String threadId = threadId(config);
		if (threadId == null) {
			return;
		}
		Span rootSpan = langfuseService.getRootSpan(threadId);
		Context enclosing = associateModelCalls ? currentNodeContext() : null;
		Context parent;
		if (enclosing != null && (rootSpan == null || rootSpan.getSpanContext()
			.getTraceId()
			.equals(Span.fromContext(enclosing).getSpanContext().getTraceId()))) {
			parent = enclosing;
		}
		else if (rootSpan != null && (!associateModelCalls || rootSpan.isRecording())) {
			parent = Context.current().with(rootSpan);
		}
		else {
			return;
		}
		ActiveNode active = startNode(nodeId, state, threadId, parent, true);
		if (associateModelCalls && active != null) {
			config.context().put(contextKey(nodeId), active);
		}
	}

	private ActiveNode startNode(String nodeId, Map<String, Object> state, String threadId, Context parent,
			boolean collectLegacyTokens) {
		Span span = null;
		try {
			int attempt = attemptCounters.computeIfAbsent(counterKey(threadId, nodeId), k -> new AtomicInteger())
				.incrementAndGet();

			span = tracer.spanBuilder(nodeId).setSpanKind(SpanKind.INTERNAL).setParent(parent).startSpan();

			span.setAttribute(ATTR_NODE_ID, nodeId);
			boolean model = langfuseService.usesModelUsage();
			span.setAttribute(LangfuseService.USAGE_VERSION,
					model ? UsageMode.MODEL.version : UsageMode.LEGACY.version);
			span.setAttribute(ATTR_NODE_ATTEMPT, attempt);
			span.setAttribute(INPUT_VALUE, render(NodeIoRegistry.extractInputs(nodeId, state)));

			// 为失败判定拍快照：记录本次执行开始时各 output key 的值
			Map<String, Object> snapshot = NodeIoRegistry.extractOutputs(nodeId, state);

			ActiveNode active = new ActiveNode(nodeId, attempt, span, snapshot, parent, new AtomicBoolean(),
					new AtomicBoolean(), model ? new NodeUsageSummary() : null, threadId);
			AtomicBoolean registered = new AtomicBoolean();
			activeNodes.compute(threadId, (key, stack) -> {
				// 断开时根 Span 先于节点清理结束；已结束的父级不能再登记新执行。
				if (associateModelCalls && !Span.fromContext(parent).isRecording()) {
					return stack;
				}
				if (collectLegacyTokens && !model) {
					LangfuseService.registerActiveAccumulator(threadId);
				}
				Deque<ActiveNode> nodes = stack == null ? new ArrayDeque<>() : stack;
				nodes.push(active);
				registered.set(true);
				return nodes;
			});
			if (!registered.get()) {
				endInterrupted(active, "Run ended before node execution started");
				return null;
			}
			return active;
		}
		catch (Exception e) {
			log.warn("Failed to start Langfuse span for node {}", nodeId, e);
			if (span != null) {
				try {
					span.end();
				}
				catch (Exception endException) {
					log.warn("Failed to clean up partially started Langfuse span for node {}", nodeId, endException);
				}
			}
			return null;
		}
	}

	public AsyncNodeActionWithConfig traceAction(String nodeId, NodeAction action) {
		if (!associateModelCalls && journal == null) {
			return AsyncNodeActionWithConfig.of(AsyncNodeAction.node_async(action));
		}
		return AsyncNodeActionWithConfig.node_async((state, config) -> {
			var execution = journal == null ? null : journal.lookup(config);
			if (!associateModelCalls) {
				return NodeRecording.apply(execution, nodeId, action, state);
			}
			ActiveNode active = configuredNode(config, nodeId);
			if (active == null || !active.span().isRecording()) {
				// MCP 的同步 Graph 调用可以没有 Langfuse 根 Span，仍有明确的在线业务来源。
				try (Scope ignored = ModelCallSource.AGENT_RUNTIME.open()) {
					return wrapOutput(null, state.data(), config,
							NodeRecording.apply(execution, nodeId, action, state));
				}
			}
			try (Scope ignored = active.context().makeCurrent()) {
				return wrapOutput(active, state.data(), config, NodeRecording.apply(execution, nodeId, action, state));
			}
			catch (Exception error) {
				// 并行执行器可能在 Future 失败时只通知 after。
				onError(nodeId, state.data(), error, config);
				throw error;
			}
		});
	}

	private Map<String, Object> wrapOutput(ActiveNode active, Map<String, Object> state, RunnableConfig config,
			Map<String, Object> result) {
		// Graph 1.1.2.2 只识别结果 Map 的第一个 Flux；沿用这个订阅入口及 Map 的迭代顺序。
		var publisher = result.entrySet().stream().filter(entry -> entry.getValue() instanceof Flux<?>).findFirst();
		if (publisher.isEmpty()) {
			publisher = result.entrySet().stream().filter(entry -> entry.getValue() instanceof Mono<?>).findFirst();
		}
		if (publisher.isEmpty()) {
			return result;
		}
		var entry = publisher.get();
		var wrapped = new LinkedHashMap<>(result);
		if (active == null) {
			Context runtime = Context.current();
			wrapped.put(entry.getKey(),
					entry.getValue() instanceof Mono<?> mono
							? mono.contextWrite(ctx -> ctx.put(REACTOR_CONTEXT_KEY, runtime))
							: ((Flux<?>) entry.getValue()).contextWrite(ctx -> ctx.put(REACTOR_CONTEXT_KEY, runtime)));
			return wrapped;
		}
		var initialState = new LinkedHashMap<>(state);
		result.forEach((key, value) -> {
			if (!(value instanceof Flux<?>) && !(value instanceof Mono<?>)) {
				initialState.put(key, value);
			}
		});
		active.streaming().set(true);
		var source = entry.getValue() instanceof Mono<?> mono ? mono.flux() : (Flux<?>) entry.getValue();
		wrapped.put(entry.getKey(), observePublisher(active, initialState, config, source));
		return wrapped;
	}

	private <T> Flux<T> observePublisher(ActiveNode initial, Map<String, Object> state, RunnableConfig config,
			Flux<T> source) {
		String threadId = threadId(config);
		return Flux.defer(() -> {
			boolean first = !initial.subscribed().getAndSet(true);
			ActiveNode node = first ? initial : Span.fromContext(initial.parent()).isRecording()
					? startNode(initial.nodeId(), state, threadId, initial.parent(), false) : null;
			if (node == null || !node.span().isRecording()) {
				return source;
			}
			var terminal = new StreamOutcome(state);
			return source.doOnNext(terminal::accept)
				.doOnComplete(() -> finishPublisher(config, threadId, node, terminal, first, false))
				.doOnError(error -> {
					terminal.error = error;
					finishPublisher(config, threadId, node, terminal, first, false);
				})
				.doFinally(signal -> {
					if (signal == SignalType.CANCEL) {
						finishPublisher(config, threadId, node, terminal, first, true);
					}
				})
				.contextWrite(context -> context.put(REACTOR_CONTEXT_KEY, node.context()));
		});
	}

	private void finishPublisher(RunnableConfig config, String threadId, ActiveNode node, StreamOutcome outcome,
			boolean first, boolean cancelled) {
		if (removeActiveNode(threadId, node) == null) {
			return;
		}
		if (first) {
			config.context().remove(contextKey(node.nodeId()), node);
		}
		if (outcome.error != null) {
			recordError(node, outcome.state, outcome.error, threadId, first);
		}
		else if (cancelled && !outcome.done) {
			endInterrupted(node, "Client disconnected before node completed");
		}
		else if (!outcome.emitted) {
			recordError(node, outcome.state, null, threadId, first);
		}
		else {
			recordSuccess(node, outcome.state, threadId, first);
		}
	}

	private static final class StreamOutcome {

		private final Map<String, Object> state;

		private volatile Throwable error;

		private volatile boolean done;

		private boolean emitted;

		private StreamOutcome(Map<String, Object> state) {
			this.state = new LinkedHashMap<>(state);
		}

		private void accept(Object value) {
			this.emitted = true;
			if (value instanceof GraphResponse<?> response) {
				var output = response.getOutput();
				if (output != null && output.isCompletedExceptionally()) {
					this.error = output.handle((result, failure) -> failure).getNow(null);
				}
				else if (response.isDone()) {
					if (response.resultValue().orElse(null) instanceof Map<?, ?> updates) {
						updates.forEach((key, result) -> {
							if (key instanceof String name) {
								this.state.put(name, result);
							}
						});
					}
					this.done = true;
				}
			}
		}

	}

	@Override
	public void after(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
		if (journal != null && config != null) {
			var execution = journal.lookup(config);
			if (execution != null)
				execution.merged(nodeId, state);
		}
		String threadId = threadId(config);
		ActiveNode active = associateModelCalls ? configuredNode(config, nodeId) : popActiveNode(threadId, nodeId);
		if (associateModelCalls && active != null) {
			if (active.streaming().get()) {
				// 并行分支回调可能只表示已返回 Publisher。
				return;
			}
			active = takeConfiguredNode(config, threadId, nodeId);
		}
		if (active == null) {
			return;
		}
		recordSuccess(active, state, threadId, true);
	}

	private void recordSuccess(ActiveNode active, Map<String, Object> state, String threadId,
			boolean collectLegacyTokens) {
		try {
			Map<String, Object> outputs = NodeIoRegistry.extractOutputs(active.nodeId(), state);
			active.span().setAttribute(OUTPUT_VALUE, render(outputs));
			if (collectLegacyTokens && active.usage() == null) {
				applyNodeTokens(active.span(), threadId);
			}

			if (producedNewOutput(active.outputSnapshot(), outputs)) {
				active.span().setStatus(StatusCode.OK);
			}
			else {
				// 节点执行完毕却没有产出任何新输出：resultSupplier 未运行，通常是 LLM 调用失败
				active.span()
					.setStatus(StatusCode.ERROR,
							"Node produced no new output; declared output keys unchanged during execution");
			}
		}
		catch (Exception e) {
			log.warn("Failed to finish Langfuse span for node {}", active.nodeId(), e);
		}
		finally {
			endSpan(active);
		}
	}

	@Override
	public void onError(String nodeId, Map<String, Object> state, Throwable ex, RunnableConfig config) {
		String threadId = threadId(config);
		ActiveNode active = associateModelCalls ? takeConfiguredNode(config, threadId, nodeId)
				: popActiveNode(threadId, nodeId);
		if (active == null) {
			return;
		}
		recordError(active, state, ex, threadId, true);
	}

	private void recordError(ActiveNode active, Map<String, Object> state, Throwable ex, String threadId,
			boolean collectLegacyTokens) {
		try {
			active.span().setAttribute(OUTPUT_VALUE, render(NodeIoRegistry.extractOutputs(active.nodeId(), state)));
			if (collectLegacyTokens && active.usage() == null) {
				applyNodeTokens(active.span(), threadId);
			}
			if (ex != null) {
				active.span().recordException(ex);
				active.span().setStatus(StatusCode.ERROR, ex.getClass().getSimpleName() + ": " + ex.getMessage());
			}
			else {
				active.span().setStatus(StatusCode.ERROR, "Node execution failed");
			}
		}
		catch (Exception e) {
			log.warn("Failed to record Langfuse span error for node {}", active.nodeId(), e);
		}
		finally {
			endSpan(active);
		}
	}

	/**
	 * 客户端主动断开时的兜底清理：结束该 threadId 下所有仍挂着的节点 span（标记为断开），并清空计数器与累加器。
	 *
	 * <p>
	 * 这是唯一会绕过 {@code after}/{@code onError} 的场景；不清理会同时造成内存泄漏和 Langfuse 上永不结束的 span。
	 */
	public void discardThread(String threadId) {
		endThread(threadId, "Client disconnected before node completed");
	}

	/**
	 * 一轮图运行正常结束（成功或失败）后的清理：清空该 threadId 的 attempt 计数器与累加器残留。
	 *
	 * <p>
	 * {@code after}/{@code onError} 只结束单个节点 span，但 {@link #attemptCounters} 是按
	 * {@code threadId#nodeId} 累积的，正常结束路径不会移除它们；不在此处清理会导致每个新 threadId
	 * 都留下计数器条目、随流量无界增长。若确有节点 span 未闭合（理论上不该发生），一并结束以防泄漏。
	 */
	public void finishThread(String threadId) {
		endThread(threadId, "Run ended before node completed");
	}

	private void endThread(String threadId, String danglingReason) {
		if (threadId == null) {
			return;
		}
		Deque<ActiveNode> stack = activeNodes.remove(threadId);
		if (stack != null) {
			stack.forEach(active -> endInterrupted(active, danglingReason));
		}
		attemptCounters.keySet().removeIf(key -> key.startsWith(threadId + "#"));
		LangfuseService.discardAccumulators(threadId);
	}

	private void endInterrupted(ActiveNode active, String reason) {
		try {
			active.span().setStatus(StatusCode.ERROR, reason);
		}
		catch (Exception e) {
			log.warn("Failed to mark interrupted span for node {}", active.nodeId(), e);
		}
		finally {
			endSpan(active);
		}
	}

	private void endSpan(ActiveNode active) {
		try {
			try {
				if (active.usage() != null) {
					active.usage().writeTo(active.span());
				}
			}
			finally {
				active.span().end();
			}
		}
		catch (RuntimeException e) {
			log.warn("Failed to end Langfuse span for node {}", active.nodeId(), e);
		}
	}

	/**
	 * 判断本次执行窗口内是否产出了新输出。
	 *
	 * <p>
	 * "新增一个 key" 或 "已有 key 的值发生变化" 都算产出。两者皆无则说明 state 完全没被这个节点改动过。
	 */
	private boolean producedNewOutput(Map<String, Object> before, Map<String, Object> after) {
		for (Map.Entry<String, Object> entry : after.entrySet()) {
			if (!before.containsKey(entry.getKey())) {
				return true;
			}
			if (!Objects.equals(before.get(entry.getKey()), entry.getValue())) {
				return true;
			}
		}
		return false;
	}

	private void applyNodeTokens(Span span, String threadId) {
		long[] tokens = LangfuseService.takeActiveAccumulator(threadId);
		// 无 LLM 调用的节点（如 PlanExecutorNode）没有 token，属预期情况
		if (tokens != null && (tokens[0] > 0 || tokens[1] > 0)) {
			// 标记为 generation，使 token 在 Langfuse 面板上作为 Usage 徽章显示
			span.setAttribute(LANGFUSE_OBSERVATION_TYPE, OBSERVATION_TYPE_GENERATION);
			span.setAttribute(GEN_AI_PROMPT_TOKENS, tokens[0]);
			span.setAttribute(GEN_AI_COMPLETION_TOKENS, tokens[1]);
			span.setAttribute(GEN_AI_TOTAL_TOKENS, tokens[0] + tokens[1]);
		}
	}

	/**
	 * 弹出该 threadId 栈顶的节点。若栈顶 nodeId 与预期不符（理论上不该发生），仍按栈顺序弹出并记日志， 避免 span 永远挂着。
	 */
	private ActiveNode popActiveNode(String threadId, String nodeId) {
		if (threadId == null) {
			return null;
		}
		AtomicReference<ActiveNode> removed = new AtomicReference<>();
		activeNodes.computeIfPresent(threadId, (key, stack) -> {
			removed.set(stack.pop());
			return stack.isEmpty() ? null : stack;
		});
		ActiveNode active = removed.get();
		if (active != null && !Objects.equals(active.nodeId(), nodeId)) {
			log.warn("Langfuse span stack mismatch: popped {} while finishing {}", active.nodeId(), nodeId);
		}
		return active;
	}

	private static String contextKey(String nodeId) {
		return NodeTracingLifecycleListener.class.getName() + "/" + nodeId;
	}

	private ActiveNode configuredNode(RunnableConfig config, String nodeId) {
		return config == null ? null : (ActiveNode) config.context().get(contextKey(nodeId));
	}

	private ActiveNode takeConfiguredNode(RunnableConfig config, String threadId, String nodeId) {
		if (config == null) {
			return null;
		}
		ActiveNode active = (ActiveNode) config.context().remove(contextKey(nodeId));
		return active == null ? null : removeActiveNode(threadId, active);
	}

	private ActiveNode removeActiveNode(String threadId, ActiveNode active) {
		AtomicBoolean removed = new AtomicBoolean();
		activeNodes.computeIfPresent(threadId, (key, stack) -> {
			removed.set(stack.remove(active));
			return stack.isEmpty() ? null : stack;
		});
		return removed.get() ? active : null;
	}

	private String threadId(RunnableConfig config) {
		return config == null ? null : config.threadId().orElse(null);
	}

	private String counterKey(String threadId, String nodeId) {
		return threadId + "#" + nodeId;
	}

	/**
	 * 把 state 子集渲染成便于在 Langfuse 上阅读的字符串，并对超长值截断。
	 */
	private String render(Map<String, Object> values) {
		if (values.isEmpty()) {
			return "{}";
		}
		Map<String, String> rendered = new LinkedHashMap<>();
		values.forEach((key, value) -> rendered.put(key, truncate(String.valueOf(value))));
		return rendered.toString();
	}

	private String truncate(String text) {
		if (text.length() <= MAX_ATTRIBUTE_CHARS) {
			return text;
		}
		return text.substring(0, MAX_ATTRIBUTE_CHARS) + "...(truncated, " + text.length() + " chars total)";
	}

}
