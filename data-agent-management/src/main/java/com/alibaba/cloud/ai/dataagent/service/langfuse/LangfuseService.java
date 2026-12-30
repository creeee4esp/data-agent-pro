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
import com.alibaba.cloud.ai.dataagent.dto.GraphRequest;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadableSpan;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * @author zihenzzz
 * @date 2026/2/16 13:54 基于 OpenTelemetry 的 Langfuse Reporter，用于追踪 LLM 调用
 */
@Slf4j
@Component
public class LangfuseService {

	private final Tracer tracer;

	private final boolean enabled;

	// AttributeKey是带联系类型的属性名。span上可以挂任意的键值对,只有Langfuse认识的那些键，才会显示在对应的位置上

	// --- Span Attribute Keys ---
	private static final AttributeKey<String> INPUT_VALUE = AttributeKey.stringKey("input.value");

	private static final AttributeKey<String> OUTPUT_VALUE = AttributeKey.stringKey("output.value");

	private static final AttributeKey<String> ATTR_AGENT_ID = AttributeKey.stringKey("data_agent.agent_id");// 项目自定义的字段

	private static final AttributeKey<String> ATTR_THREAD_ID = AttributeKey.stringKey("data_agent.thread_id");

	private static final AttributeKey<Boolean> ATTR_NL2SQL_ONLY = AttributeKey.booleanKey("data_agent.nl2sql_only");

	private static final AttributeKey<Boolean> ATTR_HUMAN_FEEDBACK = AttributeKey
		.booleanKey("data_agent.human_feedback");

	private static final AttributeKey<String> ERROR_TYPE = AttributeKey.stringKey("error.type");

	private static final AttributeKey<Boolean> ATTR_PAUSED = AttributeKey.booleanKey("data_agent.paused");

	private static final AttributeKey<String> ATTR_REWIND_TARGET = AttributeKey.stringKey("data_agent.rewind_target");

	private static final AttributeKey<String> ATTR_REWIND_FROM_THREAD = AttributeKey
		.stringKey("data_agent.rewind_from_thread");

	private static final AttributeKey<String> ERROR_MESSAGE = AttributeKey.stringKey("error.message");

	/** Langfuse 的 trace 级 tag，可以在 trace 列表里筛选 */
	private static final AttributeKey<List<String>> TRACE_TAGS = AttributeKey.stringArrayKey("langfuse.trace.tags");

	/** 每个 threadId 当前的根 span，供节点级子 span 作为父 span 挂载 */
	private static final ConcurrentHashMap<String, Span> ROOT_SPANS = new ConcurrentHashMap<>();

	public LangfuseService(Tracer langfuseTracer, OpenTelemetryConfig openTelemetryConfig) {
		this.tracer = langfuseTracer;
		this.enabled = openTelemetryConfig.isEnabled();
	}

	/**
	 * 开始一个 Graph 流式处理的 Span，记录完整的请求上下文
	 */
	public Span startLLMSpan(String spanName, GraphRequest request) {
		if (!enabled) {
			return Span.getInvalid();
		}

		try {
			Span span = tracer.spanBuilder(spanName)
				.setSpanKind(SpanKind.CLIENT)
				.setParent(Context.current())
				.startSpan();

			String inputValue = String.format(
					"{\"query\":\"%s\",\"agentId\":\"%s\",\"threadId\":\"%s\",\"nl2sqlOnly\":%s,\"humanFeedback\":%s}",
					request.getQuery() != null ? request.getQuery() : "",
					request.getAgentId() != null ? request.getAgentId() : "",
					request.getThreadId() != null ? request.getThreadId() : "", request.isNl2sqlOnly(),
					request.isHumanFeedback());
			span.setAttribute(INPUT_VALUE, inputValue);
			span.setAttribute(ATTR_AGENT_ID, request.getAgentId() != null ? request.getAgentId() : "");
			span.setAttribute(ATTR_THREAD_ID, request.getThreadId() != null ? request.getThreadId() : "");
			span.setAttribute(ATTR_NL2SQL_ONLY, request.isNl2sqlOnly());
			span.setAttribute(ATTR_HUMAN_FEEDBACK, request.isHumanFeedback());

			// 初始化该 threadId 的 token 累计器
			if (request.getThreadId() != null) {
				ROOT_SPANS.put(request.getThreadId(), span);
			}

			return span;
		}
		catch (Exception e) {
			log.error("Failed to start OTel span", e);
			return Span.getInvalid();
		}
	}

	/**
	 * 取出该 threadId 当前的根 span，供节点级子 span 作为父 span 使用。
	 * @return 根 span；若 Langfuse 未启用、该轮运行尚未开始或已结束则返回 {@code null}
	 */
	public Span getRootSpan(String threadId) {
		return threadId == null ? null : ROOT_SPANS.get(threadId);
	}

	/**
	 * 删除该 threadId 的根 span 引用。
	 *
	 * <p>
	 * 供客户端主动断开（{@code stopStreamProcessing}）和运行结束时兜底清理，避免内存泄漏。
	 */
	public static void forgetRootSpan(String threadId) {
		if (threadId == null) {
			return;
		}
		ROOT_SPANS.remove(threadId);
	}

	/**
	 * 回退时运行换到了新的 threadId：根 span 跟着挂到新 threadId 下，节点 span 才能找到父级。
	 */
	public static void moveRootSpan(String fromThreadId, String toThreadId) {
		if (fromThreadId == null || toThreadId == null) {
			return;
		}
		Span span = ROOT_SPANS.remove(fromThreadId);
		if (span != null) {
			ROOT_SPANS.put(toThreadId, span);
		}
	}

	/**
	 * 在恢复的根 span 上记下从哪个节点重跑；回退时还记下原来的 threadId 和新的 threadId。
	 */
	public void markResume(Span span, String targetNode, String fromThreadId, String threadId) {
		if (!enabled || span == null || !span.isRecording()) {
			return;
		}
		try {
			span.setAttribute(ATTR_REWIND_TARGET, targetNode != null ? targetNode : "");
			if (fromThreadId != null) {
				span.setAttribute(ATTR_REWIND_FROM_THREAD, fromThreadId);
				span.setAttribute(ATTR_THREAD_ID, threadId != null ? threadId : "");
			}
		}
		catch (Exception e) {
			log.warn("Failed to record resume attributes on span", e);
		}
	}

	/**
	 * 在 trace 上记下这一轮没能完成的原因（stop-explain spec 4.3）：加 tag {@code stop:<原因>}，保留已有的 tag。
	 */
	public void markStop(String threadId, String reason) {
		Span span = getRootSpan(threadId);
		if (!enabled || span == null || !span.isRecording()) {
			return;
		}
		try {
			List<String> tags = new ArrayList<>();
			if (span instanceof ReadableSpan readable) {
				List<String> existing = readable.getAttribute(TRACE_TAGS);
				if (existing != null) {
					tags.addAll(existing);
				}
			}
			tags.add("stop:" + reason);
			span.setAttribute(TRACE_TAGS, tags);
			span.setAttribute(traceMetadata("stop_reason"), String.valueOf(reason));
		}
		catch (Exception e) {
			log.warn("Failed to record stop reason on span", e);
		}
	}

	/**
	 * 在 trace 上记下这一轮的追问路线，用于在 Langfuse 里按 tag 筛选、按 metadata 对比（spec 6.9）。根 span
	 * 结束时才导出，所以路线在本轮中途变了（复用失败、兜底） 再调一次即可，以最后一次为准。
	 * @param type NEW、REFINE、EXTEND、ABOUT_RESULT
	 * @param executed REUSE 或 FULL
	 */
	public void markFollowUp(String threadId, String type, String rule, String executed, Integer basedOnTurn,
			String fallback) {
		Span span = getRootSpan(threadId);
		if (!enabled || span == null || !span.isRecording()) {
			return;
		}
		try {
			List<String> tags = new ArrayList<>();
			tags.add("follow-up:" + type);
			tags.add("route:" + executed);
			if (fallback != null) {
				tags.add("route:fallback");
			}
			span.setAttribute(TRACE_TAGS, tags);
			span.setAttribute(traceMetadata("follow_up_type"), String.valueOf(type));
			span.setAttribute(traceMetadata("follow_up_rule"), String.valueOf(rule));
			span.setAttribute(traceMetadata("follow_up_executed"), String.valueOf(executed));
			span.setAttribute(traceMetadata("follow_up_based_on_turn"),
					basedOnTurn == null ? "" : basedOnTurn.toString());
			span.setAttribute(traceMetadata("follow_up_fallback"), fallback == null ? "" : fallback);
		}
		catch (Exception e) {
			log.warn("Failed to record follow-up route on span", e);
		}
	}

	private static AttributeKey<String> traceMetadata(String key) {
		return AttributeKey.stringKey("langfuse.trace.metadata." + key);
	}

	/**
	 * 结束 Span（成功），附带累计的 token 用量
	 */
	public void endSpanSuccess(Span span, String threadId, String output) {
		if (!enabled || span == null || !span.isRecording()) {
			return;
		}

		try {
			span.setAttribute(OUTPUT_VALUE, output != null ? output : "");
			forgetRootSpan(threadId);
			span.setStatus(StatusCode.OK);
		}
		catch (Exception e) {
			log.error("Failed to end OTel span", e);
		}
		finally {
			span.end();
		}
	}

	/**
	 * 结束 Span（失败）
	 */
	public void endSpanError(Span span, String threadId, Exception error) {
		if (!enabled || span == null || !span.isRecording()) {
			return;
		}

		try {
			String errorType = error.getClass().getSimpleName();
			String errorMessage = error.getMessage() != null ? error.getMessage() : "";

			span.setAttribute(ERROR_TYPE, errorType);
			span.setAttribute(ERROR_MESSAGE, errorMessage);
			forgetRootSpan(threadId);
			span.setStatus(StatusCode.ERROR, errorType + ": " + errorMessage);
			span.recordException(error);
		}
		catch (Exception e) {
			log.error("Failed to record span error", e);
		}
		finally {
			span.end();
		}
	}

	/**
	 * 结束 Span（用户暂停）：记下已输出的内容并标记 paused。恢复后另开一段根 span（graph-resume）。
	 */
	public void endSpanPaused(Span span, String threadId, String output) {
		if (!enabled || span == null || !span.isRecording()) {
			return;
		}

		try {
			span.setAttribute(OUTPUT_VALUE, output != null ? output : "");
			span.setAttribute(ATTR_PAUSED, true);
			forgetRootSpan(threadId);
			span.setStatus(StatusCode.OK);
		}
		catch (Exception e) {
			log.error("Failed to end paused OTel span", e);
		}
		finally {
			span.end();
		}
	}

}
