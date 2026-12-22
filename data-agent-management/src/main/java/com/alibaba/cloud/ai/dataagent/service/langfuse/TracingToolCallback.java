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

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * 给工具回调包一层：模型每调用一次工具，就建一个 Langfuse tool span，记录工具名、模型给的参数、工具返回的结果和耗时。
 * <p>
 * 父级是调用时的当前 span。工具由 Spring AI 在一次 {@code ChatClient.call()} 内部同步执行，此时
 * {@link LlmTracingAdvisor} 已把这次调用的 generation span 设为当前 span，所以 tool span 挂在对应的 llm 下面。
 */
public final class TracingToolCallback implements ToolCallback {

	private static final AttributeKey<String> OBSERVATION_TYPE = AttributeKey.stringKey("langfuse.observation.type");

	private static final AttributeKey<String> INPUT_VALUE = AttributeKey.stringKey("input.value");

	private static final AttributeKey<String> OUTPUT_VALUE = AttributeKey.stringKey("output.value");

	/** 单个属性值的上限，避免超长的工具结果把 span 撑爆（和节点 span 一致）。 */
	static final int MAX_ATTRIBUTE_CHARS = 8_000;

	private final ToolCallback delegate;

	private final Tracer tracer;

	public TracingToolCallback(ToolCallback delegate, Tracer tracer) {
		this.delegate = delegate;
		this.tracer = tracer;
	}

	/**
	 * 把一组工具回调都包上一层; tracer为null时原样返回
	 */

	public static List<ToolCallback> wrap(List<ToolCallback> callbacks, Tracer tracer) {
		if (tracer == null) {
			return callbacks;
		}

		List<ToolCallback> wrapped = new ArrayList<>(callbacks.size());
		for (ToolCallback callback : callbacks) {
			wrapped.add(new TracingToolCallback(callback, tracer));
		}
		return wrapped;
	}

	@Override
	public ToolDefinition getToolDefinition() {
		return delegate.getToolDefinition();
	}

	@Override
	public ToolMetadata getToolMetadata() {
		return delegate.getToolMetadata();
	}

	@Override
	public String call(String toolInput) {
		return traced(toolInput, () -> delegate.call(toolInput));
	}

	@Override
	public String call(String toolInput, ToolContext toolContext) {
		return traced(toolInput, () -> delegate.call(toolInput, toolContext));
	}

	private String traced(String toolInput, Supplier<String> work) {
		Span span = tracer.spanBuilder(delegate.getToolDefinition().name()).setSpanKind(SpanKind.INTERNAL).startSpan();
		span.setAttribute(OBSERVATION_TYPE, "tool");
		span.setAttribute(INPUT_VALUE, truncate(toolInput));
		try (Scope ignored = span.makeCurrent()) {
			String result = work.get();
			span.setAttribute(OUTPUT_VALUE, truncate(result));
			return result;
		}
		catch (RuntimeException e) {
			span.recordException(e);
			span.setStatus(StatusCode.ERROR, e.getClass().getSimpleName() + ": " + e.getMessage());
			throw e;
		}
		finally {
			span.end();
		}
	}

	private static String truncate(String text) {
		if (text == null) {
			return "";
		}
		if (text.length() <= MAX_ATTRIBUTE_CHARS) {
			return text;
		}
		return text.substring(0, MAX_ATTRIBUTE_CHARS) + "...(truncated, " + text.length() + " chars total)";
	}

}
