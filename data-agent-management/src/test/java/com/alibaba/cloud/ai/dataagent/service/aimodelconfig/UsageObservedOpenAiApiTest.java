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
package com.alibaba.cloud.ai.dataagent.service.aimodelconfig;

import com.alibaba.cloud.ai.dataagent.service.langfuse.ModelCallSource;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.UsageObservedOpenAiApi.ObservationMode;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.UsageObservedOpenAiApi.StreamUsageContract;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivestreams.Subscription;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.ModelOptionsUtils;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionFinishReason;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.Role;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.ai.openai.api.OpenAiApi.EmbeddingRequest;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.core.ResolvableType;
import org.springframework.core.codec.EncodingException;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.codec.json.Jackson2JsonEncoder;
import org.springframework.mock.http.client.reactive.MockClientHttpRequest;
import org.springframework.mock.http.client.reactive.MockClientHttpResponse;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.util.MimeType;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@Timeout(10)
class UsageObservedOpenAiApiTest {

	private static final String BASE_URL = "https://model.example.invalid";

	private static final String CHAT_PATH = "/custom/chat";

	private static final String EMBEDDING_PATH = "/custom/embeddings";

	private static final String MODEL = "requested-model";

	private static final String USAGE = """
			{"prompt_tokens":7,"completion_tokens":2,"total_tokens":9}
			""";

	private static final String USAGE_DETAILS = "{\"input\":7,\"output\":2,\"total\":9}";

	private final RecordingExporter exporter = new RecordingExporter();

	private final SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
		.addSpanProcessor(SimpleSpanProcessor.create(this.exporter))
		.build();

	private final RestClient.Builder restClient = RestClient.builder();

	private final MockRestServiceServer server = MockRestServiceServer.bindTo(this.restClient).build();

	@AfterEach
	void closeTracerProvider() {
		this.tracerProvider.close();
	}

	@Test
	void shadowKeepsProviderCachedInputSeparateFromTotalInput() {
		// 缓存输入是总输入的子集，多轮汇总后无法恢复逐请求折扣。
		String usage = """
				{"prompt_tokens":7,"completion_tokens":2,"total_tokens":9,"prompt_tokens_details":{"cached_tokens":4}}
				""";
		server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(withSuccess(chatResponse(usage), MediaType.APPLICATION_JSON));
		var api = new UsageObservedOpenAiApi(BASE_URL, new SimpleApiKey("fake-key"), new HttpHeaders(), CHAT_PATH,
				EMBEDDING_PATH, restClient, WebClient.builder(), RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER,
				tracerProvider.get("test"), StreamUsageContract.OPENAI, ObservationMode.SHADOW);
		assertEquals(4, api.chatCompletionEntity(chatRequest(false)).getBody().usage().promptTokensDetails().cachedTokens());
		assertEquals("4", attribute(onlySpan(), "metadata.cached_input_tokens"));
		assertEquals("7", attribute(onlySpan(), "metadata.input_tokens"));
		assertNull(attribute(onlySpan(), "usage_details"));
	}

	@Test
	void synchronousChatKeepsHeadersRequestAndResponseAndReportsUsage() {
		// 按供应商原始字段读取用量，同时验证父类发出的请求与返回的内容。
		this.server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andExpect(method(HttpMethod.POST))
			.andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer fake-key"))
			.andExpect(header("X-Base-Header", "base"))
			.andExpect(header("X-Request-Header", "request"))
			.andExpect(jsonPath("$.model").value(MODEL))
			.andExpect(jsonPath("$.stream").value(false))
			.andExpect(jsonPath("$.messages[0].content").value("hello"))
			.andRespond(withSuccess(chatResponse(USAGE), MediaType.APPLICATION_JSON)
				.header("X-Provider-Header", "response"));
		var requestHeaders = new HttpHeaders();
		requestHeaders.add("X-Request-Header", "request");

		var response = syncApi().chatCompletionEntity(chatRequest(false), requestHeaders);

		assertEquals(HttpStatus.OK, response.getStatusCode());
		assertEquals("response", response.getHeaders().getFirst("X-Provider-Header"));
		var body = response.getBody();
		assertEquals("chat-1", body.id());
		assertEquals("answer", body.choices().get(0).message().content());
		assertEquals(7, body.usage().promptTokens());
		SpanData span = onlySpan();
		assertEquals("generation", attribute(span, "type"));
		assertEquals("provider-model", attribute(span, "model.name"));
		assertEquals("unattributed", attribute(span, "metadata.call_source"));
		assertEquals("model-v1", attribute(span, "metadata.usage_version"));
		assertEquals("incomplete", attribute(span, "metadata.cost_status"));
		assertNull(attribute(span, "cost_details"));
		assertEquals(StatusCode.OK, span.getStatus().getStatusCode());
		assertEquals(SpanKind.CLIENT, span.getKind());
		assertTrue(span.getStartEpochNanos() > 0);
		assertTrue(span.getEndEpochNanos() >= span.getStartEpochNanos());
		assertUsage(span, "success", "provider_reported", USAGE_DETAILS);
		this.server.verify();
	}

	@Test
	void chatOverloadsEachRecordOneAttempt() {
		this.server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andRespond(withSuccess(chatResponse(USAGE), MediaType.APPLICATION_JSON));
		this.server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andRespond(withSuccess(chatResponse(USAGE), MediaType.APPLICATION_JSON));
		var api = streamApi(sse(openAiUsageChunk(USAGE), "[DONE]"), StreamUsageContract.OPENAI);

		api.chatCompletionEntity(chatRequest(false));
		api.chatCompletionEntity(chatRequest(false), new HttpHeaders());
		StepVerifier.create(api.chatCompletionStream(chatRequest(true))).expectNextCount(1).verifyComplete();
		StepVerifier.create(api.chatCompletionStream(chatRequest(true), new HttpHeaders()))
			.expectNextCount(1)
			.verifyComplete();

		assertEquals(List.of("model.chat", "model.chat", "model.chat.stream", "model.chat.stream"),
				this.exporter.spans.stream().map(SpanData::getName).toList());
		assertEquals(4L, this.exporter.spans.stream().map(SpanData::getSpanId).distinct().count());
		this.server.verify();
	}

	@Test
	void embeddingPreservesExplicitZeroAndOmitsAbsentOutput() {
		this.server.expect(requestTo(BASE_URL + EMBEDDING_PATH))
			.andExpect(jsonPath("$.input[0]").value("hello"))
			.andRespond(withSuccess("""
					{"object":"list","model":"embedding-model","data":[{"index":0,"embedding":[0.25]}],
					 "usage":{"prompt_tokens":0,"total_tokens":0}}
					""", MediaType.APPLICATION_JSON));

		var response = syncApi().embeddings(new EmbeddingRequest<>(List.of("hello"), MODEL));

		assertEquals(0.25f, response.getBody().data().get(0).embedding()[0]);
		SpanData span = onlySpan();
		assertEquals("embedding", attribute(span, "type"));
		assertEquals("embedding-model", attribute(span, "model.name"));
		assertUsage(span, "success", "provider_reported", "{\"input\":0,\"total\":0}");
		this.server.verify();
	}

	@Test
	void embeddingIoFailureEndsOnlyItsOwnAttemptAndKeepsTheCause() {
		// 连接中断不应被当成本地校验失败，也不能用零替代缺失的用量。
		var failure = new IOException("embedding connection closed");
		this.server.expect(requestTo(BASE_URL + EMBEDDING_PATH)).andRespond(request -> {
			throw failure;
		});
		var api = syncApi();
		try (var ignored = ModelCallSource.EMBEDDING_RUNTIME.open()) {
			var error = assertThrows(ResourceAccessException.class,
					() -> api.embeddings(new EmbeddingRequest<>(List.of("hello"), MODEL)));
			assertSame(failure, error.getCause());
		}
		this.server.verify();
		var span = onlySpan();
		assertEquals("model.embedding", span.getName());
		assertEquals(MODEL, attribute(span, "model.name"));
		assertEquals("embedding_runtime", attribute(span, "metadata.call_source"));
		assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
		assertUsage(span, "error", "unavailable", null);
	}

	@Test
	void partialChatUsageContainsOnlyReportedCounts() {
		this.server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andRespond(withSuccess(chatResponse("{\"completion_tokens\":0}"), MediaType.APPLICATION_JSON));

		syncApi().chatCompletionEntity(chatRequest(false));

		assertUsage(onlySpan(), "success", "partial", "{\"output\":0}");
	}

	@Test
	void streamRecordsOnlyOnSubscriptionAndUsesFinalCumulativeSnapshot() {
		// 多帧携带累计用量时，验证返回原始帧、调用次数及最终快照均不受影响。
		String response = sse(contentChunk("a", "{\"prompt_tokens\":7,\"completion_tokens\":1,\"total_tokens\":8}"),
				contentChunk("b", USAGE), openAiUsageChunk(USAGE), "[DONE]");
		var calls = new AtomicInteger();
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.OPENAI, request -> {
			calls.incrementAndGet();
			assertEquals(HttpMethod.POST, request.method());
			assertEquals(BASE_URL + CHAT_PATH, request.url().toString());
			return Mono.just(sseResponse(response));
		});
		var stream = api.chatCompletionStream(chatRequest(true));

		assertEquals(0, calls.get());
		assertTrue(this.exporter.spans.isEmpty());
		StepVerifier.create(stream, 0)
			.thenRequest(1)
			.assertNext(chunk -> {
				assertEquals("a", chunk.choices().get(0).delta().content());
				assertEquals(8, chunk.usage().totalTokens());
			})
			.thenRequest(2)
			.assertNext(chunk -> {
				assertEquals("b", chunk.choices().get(0).delta().content());
				assertEquals(9, chunk.usage().totalTokens());
			})
			.assertNext(chunk -> {
				assertTrue(chunk.choices().isEmpty());
				assertEquals(9, chunk.usage().totalTokens());
			})
			.verifyComplete();

		assertEquals(1, calls.get());
		assertUsage(onlySpan(), "success", "provider_reported", USAGE_DETAILS);
		StepVerifier.create(stream).expectNextCount(3).verifyComplete();
		assertEquals(2, calls.get());
		assertEquals(2, this.exporter.spans.size());
		assertNotEquals(this.exporter.spans.get(0).getSpanId(), this.exporter.spans.get(1).getSpanId());
		assertUsage(this.exporter.spans.get(1), "success", "provider_reported", USAGE_DETAILS);
	}

	@Test
	void deepSeekFinishCarriesUsageWithoutAUsageOnlyFrame() {
		String finish = """
				{"id":"chat-1","model":"deepseek-test","choices":[{"index":0,"delta":{"content":""},
				"finish_reason":"stop"}],"usage":%s}
				""".formatted(USAGE).strip().replace("\n", "");
		var api = streamApi(sse(contentChunk("answer", "null"), finish, "[DONE]"), StreamUsageContract.DEEPSEEK);

		StepVerifier.create(api.chatCompletionStream(chatRequest(true))).expectNextCount(2).verifyComplete();

		SpanData span = onlySpan();
		assertEquals("deepseek-test", attribute(span, "model.name"));
		assertUsage(span, "success", "provider_reported", USAGE_DETAILS);
	}

	@Test
	void deepSeekToolRequestsUseTheirOwnFinalUsageAfterSpringMergesTheChunks() {
		// 两轮分别发送真实格式的 SSE，父类合并工具分片后仍应记录各自末帧用量。
		var exchanges = new AtomicInteger();
		String nextUsage = "{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}";
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.DEEPSEEK,
				request -> Mono.just(sseResponse(exchanges.incrementAndGet() == 1
						? deepSeekToolStream("first", "null", USAGE)
						: deepSeekToolStream("second", USAGE, nextUsage))));

		StepVerifier.create(api.chatCompletionStream(chatRequest(true)))
			.assertNext(chunk -> assertEquals("call-first", chunk.choices().get(0).delta().toolCalls().get(0).id()))
			.verifyComplete();
		StepVerifier.create(api.chatCompletionStream(chatRequest(true)))
			.assertNext(chunk -> assertEquals("call-second", chunk.choices().get(0).delta().toolCalls().get(0).id()))
			.verifyComplete();

		assertEquals(2, exchanges.get());
		assertEquals(2, this.exporter.spans.size());
		assertNotEquals(this.exporter.spans.get(0).getSpanId(), this.exporter.spans.get(1).getSpanId());
		assertUsage(this.exporter.spans.get(0), "success", "provider_reported", USAGE_DETAILS);
		assertUsage(this.exporter.spans.get(1), "success", "provider_reported",
				"{\"input\":12,\"output\":3,\"total\":15}");
	}

	@Test
	void deepSeekDoesNotReportEarlierUsageCarriedForwardByTheToolMerge() {
		// 末帧没有 Usage，Spring 合并结果仍带上中间帧用量，观测不得采用该值。
		var api = streamApi(deepSeekToolStream("earlier-usage", USAGE, null), StreamUsageContract.DEEPSEEK);

		StepVerifier.create(api.chatCompletionStream(chatRequest(true)))
			.assertNext(chunk -> {
				assertEquals("call-earlier-usage", chunk.choices().get(0).delta().toolCalls().get(0).id());
				assertEquals(9, chunk.usage().totalTokens());
			})
			.verifyComplete();

		assertUsage(onlySpan(), "success", "unavailable", null);
	}

	@Test
	void deepSeekStreamingModelRecordsSeparateUsageForEachToolRound() throws InterruptedException {
		// 走 Spring AI 的流式工具递归，校验两轮工具处理和最终回答各有一笔用量。
		var exchanges = new AtomicInteger();
		var toolExecutions = new AtomicInteger();
		String secondUsage = "{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}";
		String answerUsage = "{\"prompt_tokens\":18,\"completion_tokens\":4,\"total_tokens\":22}";
		String finish = """
				{"id":"answer","model":"deepseek-test","choices":[{"index":0,"delta":{"content":""},
				"finish_reason":"stop"}],"usage":%s}
				""".formatted(answerUsage).strip().replace("\n", "");
		List<String> responses = List.of(deepSeekToolStream("first", "null", USAGE),
				deepSeekToolStream("second", "null", secondUsage),
				sse(contentChunk("answer", "null"), finish, "[DONE]"));
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.DEEPSEEK,
				request -> Mono.just(sseResponse(responses.get(exchanges.getAndIncrement()))));
		var tool = FunctionToolCallback.builder("probe", (ProbeInput input) -> {
			toolExecutions.incrementAndGet();
			return "tool result";
		}).description("Return a tool result").inputType(ProbeInput.class).build();
		var options = OpenAiChatOptions.builder().model(MODEL).toolCallbacks(tool).build();
		var model = OpenAiChatModel.builder().openAiApi(api).defaultOptions(options).build();

		StepVerifier.create(model.stream(new Prompt("hello")))
			.assertNext(response -> assertEquals("answer", response.getResult().getOutput().getText()))
			.expectNextCount(1)
			.verifyComplete();

		assertEquals(2, toolExecutions.get());
		assertEquals(3, exchanges.get());
		assertTrue(this.exporter.exported.tryAcquire(3, 5, TimeUnit.SECONDS));
		assertEquals(3, this.exporter.spans.size());
		assertEquals(3L, this.exporter.spans.stream().map(SpanData::getSpanId).distinct().count());
		assertEquals(List.of("{\"input\":12,\"output\":3,\"total\":15}", "{\"input\":18,\"output\":4,\"total\":22}",
				USAGE_DETAILS), this.exporter.spans.stream().map(span -> attribute(span, "usage_details")).sorted().toList());
		assertTrue(this.exporter.spans.stream()
			.allMatch(span -> "provider_reported".equals(attribute(span, "metadata.usage_status"))));
	}

	@Test
	void deepSeekDoesNotConfirmUsageWithoutTheProtocolTerminator() {
		String finish = """
				{"id":"chat-no-done","model":"deepseek-test","choices":[{"index":0,"delta":{},
				"finish_reason":"stop"}],"usage":%s}
				""".formatted(USAGE).strip().replace("\n", "");
		var api = streamApi(sse(finish), StreamUsageContract.DEEPSEEK);

		StepVerifier.create(api.chatCompletionStream(chatRequest(true)))
			.assertNext(chunk -> assertEquals(9, chunk.usage().totalTokens()))
			.verifyComplete();

		assertUsage(onlySpan(), "success", "unavailable", null);
	}

	@Test
	void streamWithoutFinalUsageDoesNotReuseAnEarlierSnapshot() {
		var api = streamApi(sse(openAiUsageChunk(USAGE), contentChunk("last", "null"), "[DONE]"),
				StreamUsageContract.OPENAI);

		StepVerifier.create(api.chatCompletionStream(chatRequest(true))).expectNextCount(2).verifyComplete();

		assertUsage(onlySpan(), "success", "unavailable", null);
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"{\"prompt_tokens\":7.9,\"completion_tokens\":2,\"total_tokens\":9}",
			"{\"prompt_tokens\":7,\"completion_tokens\":-1,\"total_tokens\":9}",
			"{\"prompt_tokens\":\"7\",\"completion_tokens\":2,\"total_tokens\":9}",
			"{\"prompt_tokens\":7,\"completion_tokens\":2,\"total_tokens\":null}" })
	void deepSeekDoesNotReportCoercedOrInvalidRawTokenCounts(String usage) {
		var api = streamApi(sse(deepSeekUsageChunk(usage), "[DONE]"), StreamUsageContract.DEEPSEEK);

		StepVerifier.create(api.chatCompletionStream(chatRequest(true)))
			.assertNext(chunk -> assertEquals(ChatCompletionFinishReason.STOP, chunk.choices().get(0).finishReason()))
			.verifyComplete();

		assertUsage(onlySpan(), "success", "unavailable", null);
	}

	@ParameterizedTest
	@ValueSource(strings = {
			"{\"prompt_tokens\":7,\"completion_tokens\":true,\"total_tokens\":9}",
			"{\"prompt_tokens\":7,\"completion_tokens\":2,\"total_tokens\":2147483648}" })
	void deepSeekPreservesParentDecodingErrorsForInvalidRawTokenTypes(String usage) {
		String response = sse(deepSeekUsageChunk(usage), "[DONE]");
		var parent = OpenAiApi.builder()
			.baseUrl(BASE_URL)
			.apiKey("fake-key")
			.webClientBuilder(WebClient.builder().exchangeFunction(r -> Mono.just(sseResponse(response))))
			.build();
		var api = streamApi(response, StreamUsageContract.DEEPSEEK);
		AtomicReference<Throwable> parentError = new AtomicReference<>();
		StepVerifier.create(parent.chatCompletionStream(chatRequest(true)))
			.expectErrorSatisfies(parentError::set)
			.verify();

		StepVerifier.create(api.chatCompletionStream(chatRequest(true))).expectErrorSatisfies(error -> {
			assertEquals(parentError.get().getClass(), error.getClass());
			assertEquals(parentError.get().getMessage(), error.getMessage());
		}).verify();

		assertUsage(onlySpan(), "error", "unavailable", null);
	}

	@Test
	void validDeepSeekRawCountsRetainZeroAndMissingCountRemainsPartial() {
		var calls = new AtomicInteger();
		List<String> payloads = List.of(USAGE, "{\"prompt_tokens\":0,\"completion_tokens\":0,\"total_tokens\":0}",
				"{\"prompt_tokens\":0,\"total_tokens\":9}");
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.DEEPSEEK,
				r -> Mono.just(sseResponse(sse(deepSeekUsageChunk(payloads.get(calls.getAndIncrement())), "[DONE]"))));

		for (int i = 0; i < payloads.size(); i++) {
			StepVerifier.create(api.chatCompletionStream(chatRequest(true))).expectNextCount(1).verifyComplete();
		}

		assertEquals(3, this.exporter.spans.size());
		assertUsage(this.exporter.spans.get(0), "success", "provider_reported", USAGE_DETAILS);
		assertUsage(this.exporter.spans.get(1), "success", "provider_reported", "{\"input\":0,\"output\":0,\"total\":0}");
		assertUsage(this.exporter.spans.get(2), "success", "partial", "{\"input\":0,\"total\":9}");
	}

	@Test
	void openAiDoesNotReportRawTokenCountsCoercedByTheParent() {
		var api = streamApi(sse(openAiUsageChunk("{\"prompt_tokens\":7.9,\"completion_tokens\":2,\"total_tokens\":9}"),
				"[DONE]"), StreamUsageContract.OPENAI);

		StepVerifier.create(api.chatCompletionStream(chatRequest(true)))
			.assertNext(chunk -> assertEquals(7, chunk.usage().promptTokens()))
			.verifyComplete();

		assertUsage(onlySpan(), "success", "unavailable", null);
	}

	@Test
	void resubscribedApiStreamDoesNotReuseTheInterruptedToolWindow() {
		var calls = new AtomicInteger();
		var aborted = new IOException("interrupted tool stream");
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.OPENAI,
				interruptedToolThenNormalStream(calls, aborted));
		var request = chatRequest(true);
		// 父类仍在组装阶段拒绝无效参数，而不是推迟到订阅。
		assertThrows(IllegalArgumentException.class, () -> api.chatCompletionStream(chatRequest(false)));
		var stream = api.chatCompletionStream(request);
		assertEquals(0, calls.get());

		StepVerifier.create(stream).expectErrorSatisfies(error -> assertSame(aborted, error.getCause())).verify();
		StepVerifier.create(stream)
			.assertNext(chunk -> assertEquals("a", chunk.choices().get(0).delta().content()))
			.assertNext(chunk -> assertEquals("b", chunk.choices().get(0).delta().content()))
			.assertNext(chunk -> {
				var toolCall = chunk.choices().get(0).delta().toolCalls().get(0);
				assertEquals("tool-followup", toolCall.id());
				assertEquals("{\"value\":\"hello\"}", toolCall.function().arguments());
			})
			.assertNext(chunk -> assertEquals(9, chunk.usage().totalTokens()))
			.verifyComplete();

		assertEquals(2, calls.get());
		assertEquals(2, this.exporter.spans.size());
		assertNotEquals(this.exporter.spans.get(0).getSpanId(), this.exporter.spans.get(1).getSpanId());
		assertUsage(this.exporter.spans.get(0), "error", "unavailable", null);
		assertUsage(this.exporter.spans.get(1), "success", "provider_reported", USAGE_DETAILS);
	}

	@Test
	void resubscribedChatModelStreamCreatesAFreshUnderlyingStream() {
		var calls = new AtomicInteger();
		var aborted = new IOException("interrupted model tool stream");
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.OPENAI,
				interruptedToolThenNormalStream(calls, aborted));
		var options = OpenAiChatOptions.builder().internalToolExecutionEnabled(false).build();
		var model = OpenAiChatModel.builder().openAiApi(api).defaultOptions(options).build();
		var stream = model.stream(new Prompt("hello"));

		StepVerifier.create(stream).expectErrorSatisfies(error -> assertSame(aborted, error.getCause())).verify();
		StepVerifier.create(stream)
			.assertNext(response -> assertEquals("a", response.getResult().getOutput().getText()))
			.assertNext(response -> assertEquals("b", response.getResult().getOutput().getText()))
			.assertNext(response -> assertEquals("{\"value\":\"hello\"}",
					response.getResult().getOutput().getToolCalls().get(0).arguments()))
			.expectNextCount(1)
			.verifyComplete();

		assertEquals(2, calls.get());
		assertEquals(2, this.exporter.spans.size());
		assertUsage(this.exporter.spans.get(0), "error", "unavailable", null);
		assertUsage(this.exporter.spans.get(1), "success", "provider_reported", USAGE_DETAILS);
	}

	@Test
	void cancellationFromDownstreamCompletionDoesNotReplaceSuccessfulUsage() {
		var api = streamApi(sse(contentChunk("answer", "null"), openAiUsageChunk(USAGE), "[DONE]"),
				StreamUsageContract.OPENAI);
		var subscription = new AtomicReference<Subscription>();
		var stream = api.chatCompletionStream(chatRequest(true))
			.doOnSubscribe(subscription::set)
			.doOnComplete(() -> subscription.get().cancel());

		StepVerifier.create(stream).expectNextCount(2).verifyComplete();

		assertUsage(onlySpan(), "success", "provider_reported", USAGE_DETAILS);
	}

	@Test
	void unverifiedStreamContractDoesNotTreatUsageAsAuthoritative() {
		var api = streamApi(sse(openAiUsageChunk(USAGE), "[DONE]"), StreamUsageContract.UNVERIFIED);

		StepVerifier.create(api.chatCompletionStream(chatRequest(true))).expectNextCount(1).verifyComplete();

		assertUsage(onlySpan(), "success", "unavailable", null);
	}

	@Test
	void cancelledStreamPropagatesCancellationAndDiscardsEvenAnApparentFinalSnapshot() {
		var cancelled = new AtomicBoolean();
		DataBuffer data = DefaultDataBufferFactory.sharedInstance.wrap(
				sse(openAiUsageChunk(USAGE)).getBytes(StandardCharsets.UTF_8));
		var body = Flux.concat(Mono.just(data), Mono.never()).doOnCancel(() -> cancelled.set(true));
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.OPENAI,
				request -> Mono.just(ClientResponse.create(HttpStatus.OK)
					.header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
					.body(body)
					.build()));

		StepVerifier.create(api.chatCompletionStream(chatRequest(true)))
			.assertNext(chunk -> assertEquals(9, chunk.usage().totalTokens()))
			.thenCancel()
			.verify();

		assertTrue(cancelled.get());
		assertUsage(onlySpan(), "cancelled", "unavailable", null);
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void cancelBeforeFirstFrameAfterExchangeCancelsUpstreamOnce(boolean headersReceived) {
		// 首帧前取消，无论等待响应头还是等待响应体，都应只释放一次正在进行的订阅。
		var subscriptions = new AtomicInteger();
		var cancellations = new AtomicInteger();
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.OPENAI, request -> {
			if (headersReceived) {
				var body = Flux.<DataBuffer>never()
					.doOnSubscribe(s -> subscriptions.incrementAndGet())
					.doOnCancel(cancellations::incrementAndGet);
				return Mono.just(ClientResponse.create(HttpStatus.OK)
					.header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
					.body(body)
					.build());
			}
			return Mono.<ClientResponse>never()
				.doOnSubscribe(s -> subscriptions.incrementAndGet())
				.doOnCancel(cancellations::incrementAndGet);
		});
		var pending = api.chatCompletionStream(chatRequest(true)).subscribe();
		try {
			assertEquals(1, subscriptions.get());
			assertTrue(this.exporter.spans.isEmpty());
		}
		finally {
			pending.dispose();
		}
		assertEquals(1, cancellations.get());
		assertEquals(StatusCode.UNSET, onlySpan().getStatus().getStatusCode());
		assertUsage(onlySpan(), "cancelled", "unavailable", null);
	}

	@Test
	void streamFailsAfterPartialOutputWithoutCreditingAnEarlierUsage() {
		// 已经交付文本和一帧用量，随后连接中断，不能把中途快照计为最终用量。
		var failure = new IllegalStateException("stream interrupted");
		DataBuffer data = DefaultDataBufferFactory.sharedInstance.wrap(
				sse(contentChunk("first", "null"), openAiUsageChunk(USAGE)).getBytes(StandardCharsets.UTF_8));
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.OPENAI,
				request -> Mono.just(ClientResponse.create(HttpStatus.OK)
					.header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
					.body(Flux.concat(Mono.just(data), Mono.error(failure)))
					.build()));
		StepVerifier.create(api.chatCompletionStream(chatRequest(true)))
			.assertNext(chunk -> assertEquals("first", chunk.choices().get(0).delta().content()))
			.assertNext(chunk -> assertEquals(9, chunk.usage().totalTokens()))
			.expectErrorSatisfies(error -> {
				// WebClient 对响应体读取失败保留已收到的 HTTP 状态，并将原异常作为 cause。
				var responseError = assertInstanceOf(WebClientResponseException.class, error);
				assertEquals(HttpStatus.OK, responseError.getStatusCode());
				assertSame(failure, responseError.getCause());
			})
			.verify();
		assertEquals(StatusCode.ERROR, onlySpan().getStatus().getStatusCode());
		assertUsage(onlySpan(), "error", "unavailable", null);
	}

	@Test
	void failedStreamPreservesTheWebClientErrorAndReportsUnavailableUsage() {
		var api = api(this.tracerProvider.get("test"), StreamUsageContract.OPENAI,
				request -> Mono.just(ClientResponse.create(HttpStatus.BAD_GATEWAY).body("stream failed").build()));

		StepVerifier.create(api.chatCompletionStream(chatRequest(true))).expectErrorSatisfies(error -> {
			var responseError = assertInstanceOf(WebClientResponseException.class,
					error);
			assertEquals(HttpStatus.BAD_GATEWAY, responseError.getStatusCode());
			assertEquals("stream failed", responseError.getResponseBodyAsString());
		}).verify();

		SpanData span = onlySpan();
		assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
		assertUsage(span, "error", "unavailable", null);
	}

	@Test
	void failedSyncRequestKeepsTheOriginalException() {
		var failure = new IllegalStateException("original HTTP failure");
		this.server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(request -> {
			throw failure;
		});

		var api = syncApi();
		assertSame(failure, assertThrows(IllegalStateException.class, () -> api.chatCompletionEntity(chatRequest(false))));

		SpanData span = onlySpan();
		assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
		assertEquals(MODEL, attribute(span, "model.name"));
		assertUsage(span, "error", "unavailable", null);
	}

	@Test
	void localValidationPreservesParentExceptionsWithoutRecordingProviderAttempts() {
		// 参数校验由父类完成，核对异常与未改造的 OpenAiApi 一致，并验证零 HTTP 交换。
		var exchanges = new AtomicInteger();
		this.restClient.requestInterceptor((request, body, execution) -> {
			exchanges.incrementAndGet();
			return execution.execute(request, body);
		});
		var parent = OpenAiApi.builder().baseUrl(BASE_URL).apiKey("fake-key").restClientBuilder(this.restClient).build();
		var api = syncApi();
		var emptyInput = new EmbeddingRequest<>(List.<String>of(), MODEL);

		assertEquals(assertThrows(IllegalArgumentException.class, () -> parent.chatCompletionEntity(null)).getMessage(),
				assertThrows(IllegalArgumentException.class, () -> api.chatCompletionEntity(null)).getMessage());
		assertEquals(
				assertThrows(IllegalArgumentException.class, () -> parent.chatCompletionEntity(chatRequest(true)))
					.getMessage(),
				assertThrows(IllegalArgumentException.class, () -> api.chatCompletionEntity(chatRequest(true)))
					.getMessage());
		assertEquals(assertThrows(IllegalArgumentException.class, () -> parent.embeddings(emptyInput)).getMessage(),
				assertThrows(IllegalArgumentException.class, () -> api.embeddings(emptyInput)).getMessage());

		assertEquals(0, exchanges.get());
		assertEquals(0, this.exporter.spans.size());
		this.server.verify();
	}

	@Test
	void networkErrorAfterExchangeStartsIsStillRecordedAsProviderFailure() {
		var failure = new IOException("connection closed");
		var exchanges = new AtomicInteger();
		this.server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(request -> {
			exchanges.incrementAndGet();
			throw failure;
		});
		var api = syncApi();

		var thrown = assertThrows(ResourceAccessException.class, () -> api.chatCompletionEntity(chatRequest(false)));

		assertSame(failure, thrown.getCause());
		assertEquals(1, exchanges.get());
		SpanData span = onlySpan();
		assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
		assertUsage(span, "error", "unavailable", null);
		this.server.verify();
	}

	@Test
	void syncRequestFactoryRejectsLocalPreparationWithoutAProviderSpan() {
		var localFailure = new IllegalArgumentException("local request factory rejected request");
		var creations = new AtomicInteger();
		var builder = RestClient.builder().requestFactory((uri, method) -> {
			creations.incrementAndGet();
			throw localFailure;
		});
		var api = transportApi(builder, WebClient.builder().exchangeFunction(noStream()),
				RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER);

		assertSame(localFailure,
				assertThrows(IllegalArgumentException.class, () -> api.chatCompletionEntity(chatRequest(false))));
		assertEquals(1, creations.get());
		assertEquals(0, this.exporter.spans.size());
	}

	@Test
	void streamingRequestEncodingFailureDoesNotCountAsATransportAttempt() {
		var writes = new AtomicInteger();
		var localFailure = new EncodingException("local encoder rejected request");
		var encoder = new Jackson2JsonEncoder() {
			@Override
			public DataBuffer encodeValue(Object value, DataBufferFactory factory, ResolvableType type,
					MimeType mimeType, Map<String, Object> hints) {
				throw localFailure;
			}
		};
		var web = WebClient.builder()
			.codecs(codecs -> codecs.defaultCodecs().jackson2JsonEncoder(encoder))
			.clientConnector((method, uri, prepare) -> {
				var request = new MockClientHttpRequest(method, uri);
				request.setWriteHandler(body -> Flux.from(body).doOnNext(buffer -> {
					writes.incrementAndGet();
					DataBufferUtils.release(buffer);
				}).then());
				return prepare.apply(request).then(Mono.error(new AssertionError("Unexpected completed write")));
			});
		var api = transportApi(this.restClient, web, RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER);

		StepVerifier.create(api.chatCompletionStream(chatRequest(true)))
			.expectErrorSatisfies(error -> assertSame(localFailure, error))
			.verify();

		assertEquals(0, writes.get());
		assertEquals(0, this.exporter.spans.size());
	}

	@Test
	void reactiveConnectionFailureBeforeBodyIsWrittenStillRecordsATransportAttempt() {
		var connections = new AtomicInteger();
		var failure = new ConnectException("connection refused");
		var web = WebClient.builder().clientConnector((method, uri, prepare) -> {
			connections.incrementAndGet();
			return Mono.error(failure);
		});
		var api = transportApi(this.restClient, web, RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER);

		StepVerifier.create(api.chatCompletionStream(chatRequest(true))).expectErrorSatisfies(error -> {
			var requestError = assertInstanceOf(WebClientRequestException.class, error);
			assertSame(failure, requestError.getCause());
		}).verify();

		assertEquals(1, connections.get());
		assertUsage(onlySpan(), "error", "unavailable", null);
	}

	@Test
	void streamingTransportRetainsBodyHeadersAndCapturedParentContext() throws Exception {
		var encodedBody = new AtomicReference<String>();
		var reply = new MockClientHttpResponse(HttpStatus.OK);
		reply.getHeaders().setContentType(MediaType.TEXT_EVENT_STREAM);
		reply.setBody(sse(openAiUsageChunk(USAGE), "[DONE]"));
		var web = WebClient.builder().clientConnector((method, uri, prepare) -> {
			assertEquals(HttpMethod.POST, method);
			assertEquals(BASE_URL + CHAT_PATH, uri.toString());
			var outgoing = new MockClientHttpRequest(method, uri);
			return prepare.apply(outgoing).then(Mono.defer(outgoing::getBodyAsString)).doOnNext(body -> {
				assertEquals("Bearer fake-key", outgoing.getHeaders().getFirst(HttpHeaders.AUTHORIZATION));
				assertEquals("unchanged", outgoing.getHeaders().getFirst("X-Request"));
				encodedBody.set(body);
			}).then(Mono.<org.springframework.http.client.reactive.ClientHttpResponse>just(reply))
				.publishOn(Schedulers.boundedElastic());
		});
		var api = transportApi(this.restClient, web, RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER);
		var headers = new HttpHeaders();
		headers.add("X-Request", "unchanged");
		var parent = this.tracerProvider.get("test").spanBuilder("caller").startSpan();

		try (var scope = parent.makeCurrent()) {
			StepVerifier.create(api.chatCompletionStream(chatRequest(true), headers)).expectNextCount(1).verifyComplete();

			var body = ModelOptionsUtils.OBJECT_MAPPER.readTree(encodedBody.get());
			assertEquals(MODEL, body.path("model").asText());
			assertEquals("hello", body.path("messages").path(0).path("content").asText());
			assertTrue(body.path("stream").asBoolean());
			SpanData span = onlySpan();
			assertEquals(parent.getSpanContext().getSpanId(), span.getParentSpanId());
			assertEquals(parent.getSpanContext().getTraceId(), span.getTraceId());
			assertUsage(span, "success", "provider_reported", USAGE_DETAILS);
		}
		finally {
			parent.end();
		}
	}

	@ParameterizedTest
	@ValueSource(ints = {200, 302, 400, 503})
	void retainedHttpResponseUsesItsStatusWithoutChangingTheBody(int statusCode) {
		HttpStatus status = HttpStatus.valueOf(statusCode);
		var handler = new DefaultResponseErrorHandler() {
			@Override
			public boolean hasError(ClientHttpResponse response) {
				// 停止 Spring 后续错误处理，测试保留响应而不抛异常的配置。
				return true;
			}

			@Override
			public void handleError(URI uri, HttpMethod method, ClientHttpResponse response) {
			}
		};
		this.server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andRespond(withStatus(status).header("X-Provider-Header", "unchanged")
				.contentType(MediaType.APPLICATION_JSON)
				.body(chatResponse(USAGE)));
		var api = transportApi(this.restClient, WebClient.builder().exchangeFunction(noStream()), handler);

		var response = api.chatCompletionEntity(chatRequest(false));

		assertEquals(status, response.getStatusCode());
		assertEquals("unchanged", response.getHeaders().getFirst("X-Provider-Header"));
		assertEquals("answer", response.getBody().choices().get(0).message().content());
		SpanData span = onlySpan();
		assertEquals(statusCode == 200 ? StatusCode.OK : StatusCode.ERROR, span.getStatus().getStatusCode());
		if (statusCode == 200) {
			assertUsage(span, "success", "provider_reported", USAGE_DETAILS);
		}
		else {
			assertUsage(span, "error", "unavailable", null);
		}
		this.server.verify();
	}

	@ParameterizedTest
	@ValueSource(ints = {400, 503})
	void defaultHttpErrorHandlerStillThrowsTheOriginalAiExceptionType(int statusCode) {
		this.server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andRespond(withStatus(HttpStatus.valueOf(statusCode)).body("provider error"));
		var api = syncApi();
		var expected = statusCode == 400 ? NonTransientAiException.class : TransientAiException.class;

		assertEquals(expected,
				assertThrows(expected, () -> api.chatCompletionEntity(chatRequest(false))).getClass());

		assertUsage(onlySpan(), "error", "unavailable", null);
		this.server.verify();
	}

	@Test
	void eachToolRoundRecordsItsOwnProviderUsage() {
		this.server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(withSuccess("""
				{"id":"chat-tool","model":"provider-model","choices":[{"index":0,"finish_reason":"tool_calls",
				 "message":{"role":"assistant","tool_calls":[{"id":"tool-1","type":"function",
				 "function":{"name":"probe","arguments":"{\\"value\\":\\"hello\\"}"}}]}}],
				 "usage":{"prompt_tokens":4,"completion_tokens":1,"total_tokens":5}}
				""", MediaType.APPLICATION_JSON));
		this.server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andExpect(jsonPath("$.messages[2].role").value("tool"))
			.andExpect(jsonPath("$.messages[2].content").value("\"tool:hello\""))
			.andRespond(withSuccess(chatResponse(USAGE), MediaType.APPLICATION_JSON));
		var tool = FunctionToolCallback.builder("probe", (ProbeInput input) -> "tool:" + input.value())
			.description("Return the provided value")
			.inputType(ProbeInput.class)
			.build();
		var options = OpenAiChatOptions.builder().model(MODEL).toolCallbacks(tool).build();
		var model = OpenAiChatModel.builder().openAiApi(syncApi()).defaultOptions(options).build();

		assertEquals("answer", model.call(new Prompt("hello")).getResult().getOutput().getText());

		assertEquals(2, this.exporter.spans.size());
		assertUsage(this.exporter.spans.get(0), "success", "provider_reported",
				"{\"input\":4,\"output\":1,\"total\":5}");
		assertUsage(this.exporter.spans.get(1), "success", "provider_reported", USAGE_DETAILS);
		this.server.verify();
	}

	@Test
	void springAiRetryRecordsFailedAndSuccessfulAttemptsSeparately() {
		this.server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
		this.server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andRespond(withSuccess(chatResponse(USAGE), MediaType.APPLICATION_JSON));
		var retry = RetryTemplate.builder().maxAttempts(2).noBackoff().retryOn(TransientAiException.class).build();
		var model = OpenAiChatModel.builder()
			.openAiApi(syncApi())
			.defaultOptions(OpenAiChatOptions.builder().model(MODEL).build())
			.retryTemplate(retry)
			.build();

		try (var ignored = ModelCallSource.AGENT_RUNTIME.open()) {
			assertEquals("answer", model.call(new Prompt("hello")).getResult().getOutput().getText());
		}

		assertEquals(2, this.exporter.spans.size());
		this.exporter.spans.forEach(span -> assertEquals("agent_runtime", attribute(span, "metadata.call_source")));
		assertNotEquals(this.exporter.spans.get(0).getSpanId(), this.exporter.spans.get(1).getSpanId());
		assertUsage(this.exporter.spans.get(0), "error", "unavailable", null);
		assertUsage(this.exporter.spans.get(1), "success", "provider_reported", USAGE_DETAILS);
		this.server.verify();
	}

	@Test
	void exhaustedRetriesKeepBothAttemptsAndPropagateLastProviderError() {
		// 两次真实 HTTP 交换均失败，最终抛出第二次错误，不能多记一次外层重试失败。
		for (String body : List.of("first failure", "last failure")) {
			this.server.expect(requestTo(BASE_URL + CHAT_PATH))
				.andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).body(body));
		}
		var retry = RetryTemplate.builder().maxAttempts(2).noBackoff().retryOn(TransientAiException.class).build();
		var model = OpenAiChatModel.builder()
			.openAiApi(syncApi())
			.defaultOptions(OpenAiChatOptions.builder().model(MODEL).build())
			.retryTemplate(retry)
			.build();
		try (var ignored = ModelCallSource.AGENT_RUNTIME.open()) {
			var error = assertThrows(TransientAiException.class, () -> model.call(new Prompt("hello")));
			assertTrue(error.getMessage().contains("last failure"));
		}
		this.server.verify();
		assertEquals(2, this.exporter.spans.size());
		assertNotEquals(this.exporter.spans.get(0).getSpanId(), this.exporter.spans.get(1).getSpanId());
		for (var span : this.exporter.spans) {
			assertEquals("agent_runtime", attribute(span, "metadata.call_source"));
			assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
			assertUsage(span, "error", "unavailable", null);
		}
	}

	@Test
	void spanStartFailureDoesNotChangeResponse() {
		Tracer broken = mock(Tracer.class);
		when(broken.spanBuilder("model.chat")).thenThrow(new IllegalStateException("tracer unavailable"));
		this.server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andRespond(withSuccess(chatResponse(USAGE), MediaType.APPLICATION_JSON));

		var response = api(broken, StreamUsageContract.OPENAI, noStream()).chatCompletionEntity(chatRequest(false));

		assertEquals(HttpStatus.OK, response.getStatusCode());
		assertEquals("answer", response.getBody().choices().get(0).message().content());
		this.server.verify();
	}

	@Test
	void spanEndFailureDoesNotCoverTheOriginalModelError() {
		Tracer broken = mock(Tracer.class);
		SpanBuilder builder = mock(SpanBuilder.class, RETURNS_SELF);
		Span span = mock(Span.class);
		when(broken.spanBuilder(anyString())).thenReturn(builder);
		when(builder.startSpan()).thenReturn(span);
		doThrow(new IllegalStateException("span exporter unavailable")).when(span).end();
		var modelFailure = new IllegalStateException("original failure");
		this.server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(request -> {
			throw modelFailure;
		});

		var api = api(broken, StreamUsageContract.OPENAI, noStream());
		assertSame(modelFailure,
				assertThrows(IllegalStateException.class, () -> api.chatCompletionEntity(chatRequest(false))));
		verify(span).end();
		this.server.verify();
	}

	private UsageObservedOpenAiApi syncApi() {
		return api(this.tracerProvider.get("test"), StreamUsageContract.OPENAI, noStream());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void verifiedStreamingExportsShadowUsageWithoutNativeBilling(boolean deepSeek) {
		String zeroAndMissing = "{\"prompt_tokens\":0,\"total_tokens\":2}";
		String finish = deepSeek ? deepSeekUsageChunk(zeroAndMissing) : openAiUsageChunk(zeroAndMissing);
		String stream = sse(contentChunk("answer", "null"), finish, "[DONE]");
		var api = new UsageObservedOpenAiApi(BASE_URL, new SimpleApiKey("fake-key"), new HttpHeaders(), CHAT_PATH,
				EMBEDDING_PATH, this.restClient,
				WebClient.builder().exchangeFunction(req -> Mono.just(sseResponse(stream))),
				RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER, this.tracerProvider.get("test"),
				deepSeek ? StreamUsageContract.DEEPSEEK : StreamUsageContract.OPENAI, ObservationMode.SHADOW);

		var chunks = api.chatCompletionStream(chatRequest(true)).collectList().block();
		assertEquals("answer", chunks.get(0).choices().get(0).delta().content());
		var span = onlySpan();
		assertEquals("span", attribute(span, "type"));
		assertEquals(deepSeek ? "deepseek" : "openai", attribute(span, "metadata.provider"));
		assertEquals("partial", attribute(span, "metadata.usage_status"));
		assertEquals("0", attribute(span, "metadata.input_tokens"));
		assertNull(attribute(span, "metadata.output_tokens"));
		assertEquals("2", attribute(span, "metadata.total_tokens"));
		assertNull(attribute(span, "usage_details"));
		assertNull(attribute(span, "model.name"));
	}

	private UsageObservedOpenAiApi transportApi(RestClient.Builder rest, WebClient.Builder web,
			ResponseErrorHandler handler) {
		return new UsageObservedOpenAiApi(BASE_URL, new SimpleApiKey("fake-key"), new HttpHeaders(), CHAT_PATH,
				EMBEDDING_PATH, rest, web, handler, this.tracerProvider.get("test"), StreamUsageContract.OPENAI);
	}

	private static ExchangeFunction interruptedToolThenNormalStream(AtomicInteger calls, IOException aborted) {
		String tool = """
				{"id":"chat-1","model":"provider-model","choices":[{"index":0,"delta":{"role":"assistant",
				"tool_calls":[{"index":0,"id":"tool-followup","type":"function",
				"function":{"name":"probe","arguments":"{\\"value\\":"}}]}}]}
				""".strip().replace("\n", "");
		String continuation = """
				{"id":"chat-1","model":"provider-model","choices":[{"index":0,"delta":{"tool_calls":[
				{"index":0,"function":{"arguments":"\\"hello\\"}"}}]}}]}
				""".strip().replace("\n", "");
		String finish = """
				{"id":"chat-1","model":"provider-model","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}
				""".strip();
		return request -> {
			if (calls.incrementAndGet() == 1) {
				var bytes = DefaultDataBufferFactory.sharedInstance.wrap(sse(tool).getBytes(StandardCharsets.UTF_8));
				return Mono.just(ClientResponse.create(HttpStatus.OK)
					.header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
					.body(Flux.concat(Mono.just(bytes), Mono.error(aborted)))
					.build());
			}
			return Mono.just(sseResponse(sse(contentChunk("a", "null"), contentChunk("b", "null"), tool, continuation, finish,
					openAiUsageChunk(USAGE), "[DONE]")));
		};
	}

	private UsageObservedOpenAiApi streamApi(String response, StreamUsageContract contract) {
		return api(this.tracerProvider.get("test"), contract, request -> Mono.just(sseResponse(response)));
	}

	private UsageObservedOpenAiApi api(Tracer tracer, StreamUsageContract contract, ExchangeFunction exchange) {
		var headers = new HttpHeaders();
		headers.add("X-Base-Header", "base");
		return new UsageObservedOpenAiApi(BASE_URL, new SimpleApiKey("fake-key"), headers, CHAT_PATH, EMBEDDING_PATH,
				this.restClient, WebClient.builder().exchangeFunction(exchange), RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER,
				tracer, contract);
	}

	private static ExchangeFunction noStream() {
		return request -> Mono.error(new AssertionError("Unexpected streaming HTTP request"));
	}

	private static ChatCompletionRequest chatRequest(boolean stream) {
		return new ChatCompletionRequest(List.of(new ChatCompletionMessage("hello", Role.USER)), MODEL, 0.0, stream);
	}

	private static String chatResponse(String usage) {
		return """
				{"id":"chat-1","model":"provider-model","choices":[{"index":0,"finish_reason":"stop",
				 "message":{"role":"assistant","content":"answer"}}],"usage":%s}
				""".formatted(usage);
	}

	private static String contentChunk(String content, String usage) {
		return """
				{"id":"chat-1","model":"provider-model","choices":[{"index":0,"delta":{"content":"%s"}}],"usage":%s}
				""".formatted(content, usage.strip()).strip();
	}

	private static String openAiUsageChunk(String usage) {
		return """
				{"id":"chat-1","model":"provider-model","choices":[],"usage":%s}
				""".formatted(usage.strip()).strip();
	}

	private static String deepSeekUsageChunk(String usage) {
		return """
				{"id":"chat-1","model":"deepseek-test","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],
				 "usage":%s}
				""".formatted(usage.strip()).strip().replace("\n", "");
	}

	private static String deepSeekToolStream(String id, String earlierUsage, String finalUsage) {
		String tool = """
				{"id":"%s","model":"deepseek-test","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[
				 {"index":0,"id":"call-%s","type":"function","function":{"name":"probe","arguments":"{}"}}]}}],
				 "usage":%s}
				""".formatted(id, id, earlierUsage.strip()).strip().replace("\n", "");
		String usageField = finalUsage == null ? "" : ",\"usage\":" + finalUsage.strip();
		String finish = """
				{"id":"%s","model":"deepseek-test","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]%s}
				""".formatted(id, usageField).strip();
		return sse(tool, finish, "[DONE]");
	}

	private static String sse(String... chunks) {
		return "data: " + String.join("\n\ndata: ", chunks) + "\n\n";
	}

	private static ClientResponse sseResponse(String contents) {
		return ClientResponse.create(HttpStatus.OK)
			.header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
			.body(contents)
			.build();
	}

	private SpanData onlySpan() {
		assertEquals(1, this.exporter.spans.size());
		return this.exporter.spans.get(0);
	}

	private static void assertUsage(SpanData span, String requestStatus, String usageStatus, String details) {
		assertEquals(requestStatus, attribute(span, "metadata.request_status"));
		assertEquals(usageStatus, attribute(span, "metadata.usage_status"));
		assertEquals(details, attribute(span, "usage_details"));
		if (details == null) {
			assertNull(attribute(span, "metadata.usage_source"));
		}
		else {
			assertEquals("provider", attribute(span, "metadata.usage_source"));
		}
	}

	private static String attribute(SpanData span, String name) {
		return span.getAttributes().get(AttributeKey.stringKey("langfuse.observation." + name));
	}

	record ProbeInput(String value) {
	}

	static final class RecordingExporter implements SpanExporter {

		private final List<SpanData> spans = new CopyOnWriteArrayList<>();

		private final Semaphore exported = new Semaphore(0);

		List<SpanData> getFinishedSpans() {
			return List.copyOf(this.spans);
		}

		@Override
		public CompletableResultCode export(Collection<SpanData> spans) {
			this.spans.addAll(spans);
			this.exported.release(spans.size());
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
