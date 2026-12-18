/*
 * Copyright 2026 the original author or authors.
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

import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 给每一次大模型调用建一个Langfuse generation span: 记录完整的prompt、回复、模型名、参数和token
 * 注册再全局ChatClient上，所有经过ChatClient的调用(LlmService, schema补全等) 都会经过这里，token只在这一处统计
 * 父span的确定方式: 调用方通过advisor参数传入的OTel上下文
 */
@Component
@Slf4j
public class LlmTracingAdvisor implements CallAdvisor, StreamAdvisor {

	/** advisor参数名: 调用方所在位置的OTel上下文 */
	public static final String PARENT_CONTEXT = "data_agent.trace.parent_context";

	private static final AttributeKey<String> OBSERVATION_TYPE = AttributeKey.stringKey("langfuse.observation.type");

	private static final AttributeKey<String> INPUT_VALUE = AttributeKey.stringKey("input.value");

	private static final AttributeKey<String> OUTPUT_VALUE = AttributeKey.stringKey("output.value");

	private static final AttributeKey<String> REQUEST_MODEL = AttributeKey.stringKey("gen_ai.request.model");

	private static final AttributeKey<String> RESPONSE_MODEL = AttributeKey.stringKey("gen_ai.response.model");

	private static final AttributeKey<Double> TEMPERATURE = AttributeKey.doubleKey("gen_ai.request.temperature");

	private static final AttributeKey<Long> MAX_TOKENS = AttributeKey.longKey("gen_ai.request.max_tokens");

	private static final AttributeKey<Long> PROMPT_TOKENS = AttributeKey.longKey("gen_ai.usage.prompt_tokens");

	private static final AttributeKey<Long> COMPLETION_TOKENS = AttributeKey.longKey("gen_ai.usage.completion_tokens");

	private static final AttributeKey<Long> TOTAL_TOKENS = AttributeKey.longKey("gen_ai.usage.total_tokens");

	private final Tracer tracer;

	public LlmTracingAdvisor(Tracer langfuseTracer) {
		this.tracer = langfuseTracer;
	}

	@Override
	public String getName() {
		return "LlmTracingAdvisor";
	}

	@Override
	public int getOrder() {
		return Ordered.LOWEST_PRECEDENCE - 1;
	}

	@Override
	public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
		Span span = start(request);
		// 设为当前 span: 同步调用里执行的工具(schema补全)以后可以挂在它下面
		try (Scope ignored = span.makeCurrent()) {
			ChatClientResponse response = chain.nextCall(request);
			finish(span, response.chatResponse() == null ? List.of() : List.of(response.chatResponse()), null);
			return response;
		}
		catch (RuntimeException e) {
			finish(span, List.of(), e);
			throw e;
		}
	}

	@Override
	public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
		Span span = start(request);
		List<ChatResponse> chunks = new ArrayList<>();
		AtomicBoolean ended = new AtomicBoolean();
		return chain.nextStream(request).doOnNext(response -> {
			if (response.chatResponse() != null) {
				chunks.add(response.chatResponse());
			}
		}).doOnComplete(() -> {
			if (ended.compareAndSet(false, true)) {
				finish(span, chunks, null);
			}
		}).doOnError(error -> {
			if (ended.compareAndSet(false, true)) {
				finish(span, chunks, error);
			}
		}).doOnCancel(() -> {
			if (ended.compareAndSet(false, true)) {
				span.setStatus(StatusCode.ERROR, "Cancelled");
				finish(span, chunks, null);
			}
		});
	}

	private Span start(ChatClientRequest request) {
		Object parent = request.context().get(PARENT_CONTEXT);
		Context parentContext = parent instanceof Context ? (Context) parent : Context.current();
		Span span = tracer.spanBuilder("llm").setSpanKind(SpanKind.CLIENT).setParent(parentContext).startSpan();
		try {
			span.setAttribute(OBSERVATION_TYPE, "generation");
			ChatOptions options = request.prompt().getOptions();
			if (options != null) {
				if (options.getModel() != null) {
					span.setAttribute(REQUEST_MODEL, options.getModel());
				}
				if (options.getTemperature() != null) {
					span.setAttribute(TEMPERATURE, options.getTemperature());
				}
				if (options.getMaxTokens() != null) {
					span.setAttribute(MAX_TOKENS, options.getMaxTokens().longValue());
				}
			}
			if (span.isRecording()) {
				span.setAttribute(INPUT_VALUE, messagesJson(request.prompt().getInstructions()));
			}
		}
		catch (RuntimeException e) {
			log.warn("Failed to record LLM request on span", e);
		}
		return span;
	}

	/**
	 * 结束span。流式调用时responses 是全部分块: 文本按顺序拼接，token取最后一个带用量的分块(DeepSeek等在最后一块给出整次用量)。
	 */
	private void finish(Span span, List<ChatResponse> responses, Throwable error) {
		try {
			StringBuilder text = new StringBuilder();
			Usage usage = null;
			String model = null;
			for (ChatResponse response : responses) {
				for (Generation generation : response.getResults()) {
					if (generation.getOutput() != null && generation.getOutput().getText() != null) {
						text.append(generation.getOutput().getText());
					}
				}
				if (response.getMetadata() != null) {
					Usage current = response.getMetadata().getUsage();
					if (current != null && current.getTotalTokens() != null && current.getTotalTokens() > 0) {
						usage = current;
					}
					if (response.getMetadata().getModel() != null && !response.getMetadata().getModel().isEmpty()) {
						model = response.getMetadata().getModel();
					}
				}
			}
			span.setAttribute(OUTPUT_VALUE, text.toString());
			if (model != null) {
				span.setAttribute(RESPONSE_MODEL, model);
			}
			if (usage != null) {
				span.setAttribute(PROMPT_TOKENS, toLong(usage.getPromptTokens()));
				span.setAttribute(COMPLETION_TOKENS, toLong(usage.getCompletionTokens()));
				span.setAttribute(TOTAL_TOKENS, toLong(usage.getTotalTokens()));
			}
			if (error != null) {
				span.recordException(error);
				span.setStatus(StatusCode.ERROR, error.getClass().getSimpleName() + ":" + error.getMessage());
			}
		}
		catch (RuntimeException e) {
			log.warn("Failed to record LLM response on span", e);
		}
		finally {
			span.end();
		}

	}

	/** 把消息列表转成 [{"role":"user","content":"..."}]，Langfuse 会按对话形式展示。 */
	private static String messagesJson(List<Message> messages) {
		List<Map<String, String>> rows = new ArrayList<>();
		for (Message message : messages) {
			Map<String, String> row = new LinkedHashMap<>();
			row.put("role", message.getMessageType().getValue());
			row.put("content", message.getText());
			rows.add(row);
		}
		try {
			return JsonUtil.getObjectMapper().writeValueAsString(rows);
		}
		catch (JsonProcessingException e) {
			return String.valueOf(rows);
		}
	}

	private static long toLong(Integer value) {
		return value == null ? 0L : value.longValue();
	}

}
