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
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LlmTracingAdvisor}：用真实的 ChatClient 和 OTel SDK，只把模型换成假的，检查 generation span
 * 的内容和父子关系。
 */
class LlmTracingAdvisorTest {

	private static final AttributeKey<String> TYPE = AttributeKey.stringKey("langfuse.observation.type");

	private static final AttributeKey<String> INPUT = AttributeKey.stringKey("input.value");

	private static final AttributeKey<String> OUTPUT = AttributeKey.stringKey("output.value");

	private static final AttributeKey<String> REQUEST_MODEL = AttributeKey.stringKey("gen_ai.request.model");

	private static final AttributeKey<String> RESPONSE_MODEL = AttributeKey.stringKey("gen_ai.response.model");

	private static final AttributeKey<Long> PROMPT_TOKENS = AttributeKey.longKey("gen_ai.usage.prompt_tokens");

	private static final AttributeKey<Long> TOTAL_TOKENS = AttributeKey.longKey("gen_ai.usage.total_tokens");

	private final RecordingExporter exporter = new RecordingExporter();

	private SdkTracerProvider tracerProvider;

	private Tracer tracer;

	private ChatClient chatClient;

	private FakeChatModel model;

	@BeforeEach
	void setUp() {
		tracerProvider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
		tracer = tracerProvider.get("test");
		model = new FakeChatModel();
		chatClient = ChatClient.builder(model).defaultAdvisors(new LlmTracingAdvisor(tracer)).build();
	}

	@AfterEach
	void tearDown() {
		tracerProvider.close();
	}

	@Test
	void call_recordsPromptReplyModelAndUsageUnderCurrentSpan() {
		Span node = tracer.spanBuilder("INTENT_RECOGNITION_NODE").startSpan();
		try (Scope ignored = node.makeCurrent()) {
			String reply = chatClient.prompt()
				.system("你是助手")
				.user("2025年有多少订单？")
				.options(ChatOptions.builder().model("deepseek-chat").temperature(0.0).build())
				.call()
				.content();
			assertEquals("答案", reply);
		}
		node.end();

		SpanData llm = only("llm");
		assertEquals("generation", llm.getAttributes().get(TYPE));
		assertEquals(node.getSpanContext().getSpanId(), llm.getParentSpanId());
		assertTrue(llm.getAttributes().get(INPUT).contains("\"role\":\"system\""));
		assertTrue(llm.getAttributes().get(INPUT).contains("2025年有多少订单？"));
		assertEquals("答案", llm.getAttributes().get(OUTPUT));
		assertEquals("deepseek-chat", llm.getAttributes().get(REQUEST_MODEL));
		assertEquals("deepseek-chat-v1", llm.getAttributes().get(RESPONSE_MODEL));
		assertEquals(100L, llm.getAttributes().get(PROMPT_TOKENS));
		assertEquals(120L, llm.getAttributes().get(TOTAL_TOKENS));
	}

	@Test
	void stream_joinsChunksAndTakesUsageFromLastChunk() {
		List<String> texts = chatClient.prompt().user("q").stream().content().collectList().block();
		assertEquals(List.of("分块一", "分块二"), texts);

		SpanData llm = only("llm");
		assertEquals("分块一分块二", llm.getAttributes().get(OUTPUT));
		assertEquals(30L, llm.getAttributes().get(TOTAL_TOKENS));
		assertEquals(StatusCode.UNSET, llm.getStatus().getStatusCode());
	}

	@Test
	void parentContextParam_winsOverThreadContext_evenWhenStreamRunsOnAnotherThread() {
		Span node = tracer.spanBuilder("SQL_GENERATE_NODE").startSpan();
		Context nodeContext = Context.current().with(node);
		// 和 StreamLlmService 一样：在调用方线程记下上下文，流在别的线程上被订阅
		Flux<String> flux = chatClient.prompt()
			.user("q")
			.advisors(spec -> spec.param(LlmTracingAdvisor.PARENT_CONTEXT, nodeContext))
			.stream()
			.content()
			.subscribeOn(Schedulers.boundedElastic());
		flux.collectList().block();
		node.end();

		assertEquals(node.getSpanContext().getSpanId(), only("llm").getParentSpanId());
	}

	@Test
	void cancelledStream_endsSpanOnceAsError() {
		// 下游只取第一块就取消（比如用户断开连接）：span 也要结束，并且只结束一次
		String first = chatClient.prompt().user("q").stream().content().take(1).blockLast();
		assertEquals("分块一", first);

		SpanData llm = only("llm");
		assertEquals(StatusCode.ERROR, llm.getStatus().getStatusCode());
		assertEquals("Cancelled", llm.getStatus().getDescription());
		assertEquals("分块一", llm.getAttributes().get(OUTPUT));
	}

	@Test
	void error_marksSpanAsErrorAndRethrows() {
		model.failCall = true;
		assertThrows(IllegalStateException.class, () -> chatClient.prompt().user("q").call().content());

		SpanData llm = only("llm");
		assertEquals(StatusCode.ERROR, llm.getStatus().getStatusCode());
		assertFalse(llm.getEvents().isEmpty(), "exception should be recorded as a span event");
	}

	@Test
	void withoutParent_startsItsOwnTrace() {
		chatClient.prompt().user("q").call().content();
		assertFalse(only("llm").getParentSpanContext().isValid());
	}

	private SpanData only(String name) {
		List<SpanData> matches = new ArrayList<>();
		for (SpanData span : exporter.spans) {
			if (span.getName().equals(name)) {
				matches.add(span);
			}
		}
		assertEquals(1, matches.size(), "spans named " + name);
		return matches.get(0);
	}

	/** 假模型：call 返回一条带用量的回复；stream 返回两块文本，用量只在最后一块。 */
	private static final class FakeChatModel implements ChatModel {

		boolean failCall;

		@Override
		public ChatResponse call(Prompt prompt) {
			if (failCall) {
				throw new IllegalStateException("model unavailable");
			}
			return response("答案", new DefaultUsage(100, 20));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(response("分块一", null), response("分块二", new DefaultUsage(25, 5)));
		}

		private static ChatResponse response(String text, DefaultUsage usage) {
			ChatResponseMetadata.Builder metadata = ChatResponseMetadata.builder().model("deepseek-chat-v1");
			if (usage != null) {
				metadata.usage(usage);
			}
			return ChatResponse.builder()
				.generations(List.of(new Generation(new AssistantMessage(text))))
				.metadata(metadata.build())
				.build();
		}

	}

	private static final class RecordingExporter implements SpanExporter {

		private final List<SpanData> spans = new CopyOnWriteArrayList<>();

		@Override
		public CompletableResultCode export(Collection<SpanData> spans) {
			this.spans.addAll(spans);
			return CompletableResultCode.ofSuccess();
		}

		@Override
		public CompletableResultCode flush() {
			return CompletableResultCode.ofSuccess();
		}

		@Override
		public CompletableResultCode shutdown() {
			return CompletableResultCode.ofSuccess();
		}

	}

}
