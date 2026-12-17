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

import com.alibaba.cloud.ai.dataagent.config.DataAgentConfiguration;
import com.alibaba.cloud.ai.dataagent.config.OpenTelemetryConfig;
import com.alibaba.cloud.ai.dataagent.common.TestFixtures;
import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ResultSetBO;
import com.alibaba.cloud.ai.dataagent.connector.accessor.Accessor;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreService;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties.UsageMode;
import com.alibaba.cloud.ai.dataagent.workflow.node.IntentRecognitionNode;
import com.alibaba.cloud.ai.dataagent.dto.search.HybridSearchRequest;
import com.alibaba.cloud.ai.dataagent.entity.AgentKnowledge;
import com.alibaba.cloud.ai.dataagent.enums.EmbeddingStatus;
import com.alibaba.cloud.ai.dataagent.event.AgentKnowledgeEmbeddingEvent;
import com.alibaba.cloud.ai.dataagent.event.AgentKnowledgeEventListener;
import com.alibaba.cloud.ai.dataagent.mapper.AgentKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.service.knowledge.AgentKnowledgeResourceManager;
import com.alibaba.cloud.ai.dataagent.properties.CodeExecutorProperties;
import com.alibaba.cloud.ai.dataagent.service.code.PythonCodeExecutorService;
import com.alibaba.cloud.ai.dataagent.service.code.sandbox.SaaSandboxPythonCodeExecutorService;
import com.alibaba.cloud.ai.dataagent.service.code.sandbox.runtime.SaaSandboxTaskRunner;
import com.alibaba.cloud.ai.dataagent.service.hybrid.retrieval.AbstractHybridRetrievalStrategy;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.dto.GraphRequest;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.service.nl2sql.Nl2SqlServiceImpl;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.UsageObservedOpenAiApi.ObservationMode;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.UsageObservedOpenAiApi.StreamUsageContract;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.UsageObservedOpenAiApiTest.RecordingExporter;
import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.service.langfuse.ModelCallSource;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreServiceImpl;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.DynamicFilterService;
import com.alibaba.cloud.ai.dataagent.service.vector.MetadataDocumentRetriever;
import com.alibaba.cloud.ai.dataagent.service.schemalink.SchemaCompletionAgent;
import com.alibaba.cloud.ai.dataagent.service.schemalink.SchemaLinkRequest;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaService;
import com.alibaba.cloud.ai.dataagent.util.DatabaseUtil;
import com.alibaba.cloud.ai.dataagent.util.JsonParseUtil;
import io.opentelemetry.context.Context;
import java.util.Optional;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.llm.impls.StreamLlmService;
import com.alibaba.cloud.ai.dataagent.util.NodeBeanUtil;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage.Role;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import org.springframework.ai.openai.api.OpenAiApi.EmbeddingRequest;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFunction;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.INTENT_RECOGNITION_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.INTENT_RECOGNITION_NODE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.TRACE_THREAD_ID;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.TRACE_USAGE_VERSION;
import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@Timeout(15)
class NodeModelTracingTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(5);

	private static final String BASE_URL = "https://model.example.invalid";

	private static final String CHAT_PATH = "/chat";

	private static final String EMBEDDING_PATH = "/embeddings";

	private static final String CHAT_RESPONSE = """
			{"id":"fixture","model":"response-model","choices":[{"index":0,"finish_reason":"stop",
			"message":{"role":"assistant","content":"{\\"answer\\":\\"ok\\"}"}}],
			"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}
			""";

	private static final String STREAM_RESPONSE = """
			data: {"id":"fixture","model":"stream-model","choices":[{"index":0,"delta":{"role":"assistant","content":"answer"}}]}

			data: {"id":"fixture","model":"stream-model","choices":[],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}

			data: [DONE]

			""";

	private final RecordingExporter exporter = new RecordingExporter();

	private final SdkTracerProvider provider = SdkTracerProvider.builder()
		.addSpanProcessor(SimpleSpanProcessor.create(exporter))
		.build();

	private final RestClient.Builder rest = RestClient.builder();

	private final MockRestServiceServer server = MockRestServiceServer.bindTo(rest).build();

	private final List<Span> roots = new CopyOnWriteArrayList<>();

	private final List<String> runs = new CopyOnWriteArrayList<>();

	@AfterEach
	void cleanup() {
		runs.forEach(LangfuseService::discardAccumulators);
		roots.forEach(Span::end);
		provider.close();
	}

	@Test
	void graphWiringAssociatesSyncChatEmbeddingAndDeferredStructuredChat() throws Exception {
		var fixture = fixture("graph", true, true);
		var captured = new CopyOnWriteArrayList<Execution>();
		expectChat(captured, null);
		expectChat(captured, null);
		server.expect(requestTo(BASE_URL + EMBEDDING_PATH)).andRespond(withSuccess("""
				{"model":"embed-model","data":[{"embedding":[0.125,0.875],"index":0}],
				"usage":{"prompt_tokens":1,"total_tokens":1}}
				""", MediaType.APPLICATION_JSON));
		expectChat(captured, null);
		var api = api(req -> Mono.error(new AssertionError("Unexpected stream")));
		var llm = llm(api);
		var caller = Thread.currentThread();
		var observedAfterCall = new AtomicReference<SpanContext>();
		var app = mock(ApplicationContext.class);
		when(app.getBean(NodeTracingLifecycleListener.class)).thenReturn(fixture.listener());
		var sync = mock(FirstNode.class);
		var deferred = mock(SecondNode.class);
		when(app.getBean(FirstNode.class)).thenReturn(sync);
		when(app.getBean(SecondNode.class)).thenReturn(deferred);
		when(sync.apply(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
			api.chatCompletionEntity(request("first", false));
			api.chatCompletionEntity(request("second", false));
			assertArrayEquals(new float[] { 0.125f, 0.875f },
					api.embeddings(new EmbeddingRequest<>(List.of("hello"), "embed-model"))
						.getBody()
						.data()
						.get(0)
						.embedding());
			return Map.of(INTENT_RECOGNITION_NODE_OUTPUT, "sync");
		});
		when(deferred.apply(org.mockito.ArgumentMatchers.any())).thenAnswer(invocation -> {
			Flux<GraphResponse<Object>> result = Flux.defer(() -> llm.callUser("hello", Structured.class))
				.doOnNext(value -> observedAfterCall.set(Span.current().getSpanContext()))
				.map(value -> GraphResponse.done(Map.of(PLANNER_NODE_OUTPUT, "deferred")))
				.subscribeOn(Schedulers.parallel());
			return Map.of("stream", result);
		});
		var beans = new NodeBeanUtil(app);
		var graph = new StateGraph(() -> Map.of(INTENT_RECOGNITION_NODE_OUTPUT, new ReplaceStrategy(),
				PLANNER_NODE_OUTPUT, new ReplaceStrategy()))
			.addNode(INTENT_RECOGNITION_NODE, beans.getNodeBeanAsync(INTENT_RECOGNITION_NODE, FirstNode.class))
			.addNode(PLANNER_NODE, beans.getNodeBeanAsync(PLANNER_NODE, SecondNode.class))
			.addEdge(START, INTENT_RECOGNITION_NODE)
			.addEdge(INTENT_RECOGNITION_NODE, PLANNER_NODE)
			.addEdge(PLANNER_NODE, END)
			.compile(CompileConfig.builder()
				.saverConfig(SaverConfig.builder().register(MemorySaver.builder().build()).build())
				.withLifecycleListener(fixture.listener())
				.build());

		var output = graph.stream(Map.of(), fixture.config()).blockLast(TIMEOUT);
		assertEquals("deferred", output.state().value(PLANNER_NODE_OUTPUT).orElseThrow());
		assertEquals(3, captured.size());
		var first = only(INTENT_RECOGNITION_NODE);
		var second = only(PLANNER_NODE);
		assertEquals(StatusCode.OK, first.getStatus().getStatusCode());
		assertEquals(StatusCode.OK, second.getStatus().getStatusCode());
		assertParent(first, fixture.root().getSpanContext());
		assertParent(second, fixture.root().getSpanContext());
		assertEquals(INTENT_RECOGNITION_NODE, first.getAttributes().get(AttributeKey.stringKey("data_agent.node_id")));
		assertEquals(1L, first.getAttributes().get(AttributeKey.longKey("data_agent.node_attempt")));
		spans("model.chat").forEach(s -> assertEquals("agent_runtime", attr(s, "metadata.call_source")));
		assertEquals(first.getSpanId(), captured.get(0).parent().getSpanId());
		assertEquals(first.getSpanId(), captured.get(1).parent().getSpanId());
		assertEquals(second.getSpanId(), captured.get(2).parent().getSpanId());
		assertNotEquals(caller, captured.get(2).thread());
		assertFalse(observedAfterCall.get().isValid());
		assertEquals(3, spans("model.chat").stream().map(SpanData::getSpanId).distinct().count());
		assertParent(spans("model.chat").get(0), first.getSpanContext());
		assertParent(spans("model.chat").get(1), first.getSpanContext());
		assertParent(spans("model.chat").get(2), second.getSpanContext());
		assertParent(only("model.embedding"), first.getSpanContext());
		assertEquals("span", attr(spans("model.chat").get(2), "type"));
		assertEquals("3", attr(spans("model.chat").get(2), "metadata.total_tokens"));
		assertFalse(Span.current().getSpanContext().isValid());
		server.verify();
	}

	@Test
	void nestedNodeRestoresOuterScopeAndUnrelatedCallIsIndependent() {
		var fixture = fixture("nested", true, true);
		var captured = new CopyOnWriteArrayList<Execution>();
		expectChat(captured, null);
		expectChat(captured, null);
		expectChat(captured, null);
		var api = api(req -> Mono.error(new AssertionError("Unexpected stream")));
		execute(fixture, INTENT_RECOGNITION_NODE, () -> {
			execute(fixture, PLANNER_NODE, () -> {
				api.chatCompletionEntity(request("nested", false));
				return Map.of(PLANNER_NODE_OUTPUT, "child");
			});
			api.chatCompletionEntity(request("outer", false));
			return Map.of(INTENT_RECOGNITION_NODE_OUTPUT, "outer");
		});
		api.chatCompletionEntity(request("unrelated", false));

		var outer = only(INTENT_RECOGNITION_NODE);
		var inner = only(PLANNER_NODE);
		assertParent(inner, outer.getSpanContext());
		assertParent(outer, fixture.root().getSpanContext());
		var chats = spans("model.chat");
		assertParent(chats.get(0), inner.getSpanContext());
		assertParent(chats.get(1), outer.getSpanContext());
		assertFalse(chats.get(2).getParentSpanContext().isValid());
		assertEquals(inner.getSpanContext(), captured.get(0).parent());
		assertEquals(outer.getSpanContext(), captured.get(1).parent());
		assertFalse(captured.get(2).parent().isValid());
		server.verify();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void concurrentPublishersAndParallelModelCallsKeepTheirNodeAcrossSchedulerHops(boolean model) {
		var fixture = fixture("parallel", true, true, model);
		var ready = Sinks.<Void>empty();
		var exchanges = new AtomicInteger();
		ExchangeFunction firstExchange = req -> {
			if (exchanges.incrementAndGet() == 3) {
				ready.tryEmitEmpty();
			}
			return ready.asMono().thenReturn(sse(STREAM_RESPONSE.replace("stream-model", "left-model")));
		};
		var leftApi = api(firstExchange, model);
		var rightApi = api(req -> {
			if (exchanges.incrementAndGet() == 3) {
				ready.tryEmitEmpty();
			}
			return ready.asMono().thenReturn(sse(STREAM_RESPONSE.replace("stream-model", "right-model")));
		}, model);
		var first = publisher(fixture, INTENT_RECOGNITION_NODE,
				() -> Map.of("flux",
						Flux.just("one", "two")
							.publishOn(Schedulers.parallel())
							.flatMap(label -> Flux.defer(() -> leftApi.chatCompletionStream(request(label, true))))
							.then(Mono.just(GraphResponse.done(Map.of(INTENT_RECOGNITION_NODE_OUTPUT, "left"))))));
		var second = publisher(fixture, PLANNER_NODE,
				() -> Map.of("flux",
						Flux.defer(() -> rightApi.chatCompletionStream(request("three", true)))
							.subscribeOn(Schedulers.boundedElastic())
							.then(Mono.just(GraphResponse.done(Map.of(PLANNER_NODE_OUTPUT, "right"))))));

		assertEquals(2L, Flux.merge(first, second).count().block(TIMEOUT));
		var left = only(INTENT_RECOGNITION_NODE);
		var right = only(PLANNER_NODE);
		assertParent(left, fixture.root().getSpanContext());
		assertParent(right, fixture.root().getSpanContext());
		var calls = spans("model.chat.stream");
		assertEquals(3, exchanges.get());
		assertEquals(3, calls.size());
		assertEquals(2L, calls.stream().filter(s -> s.getParentSpanId().equals(left.getSpanId())).count());
		assertEquals(1L, calls.stream().filter(s -> s.getParentSpanId().equals(right.getSpanId())).count());
		if (model) {
			assertEquals(6L, count(left, "known_total_tokens"));
			assertEquals(3L, count(right, "known_total_tokens"));
			assertEquals(2L, count(left, "usage_complete"));
			assertEquals(1L, count(right, "usage_complete"));
		}
		calls.forEach(span -> {
			assertEquals(fixture.root().getSpanContext().getTraceId(), span.getTraceId());
			if (model) {
				assertEquals("{\"input\":1,\"output\":2,\"total\":3}", attr(span, "usage_details"));
			}
			else {
				assertEquals("3", attr(span, "metadata.total_tokens"));
			}
			var parent = span.getParentSpanId().equals(left.getSpanId()) ? left : right;
			assertEquals(parent == left ? "left-model" : "right-model", attr(span, model ? "model.name" : "metadata.model_name"));
		});
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void streamSettlesBeforeNodeEndAndOnlyLegacyAccumulatesFrames(boolean model) {
		var fixture = fixture("stream-accounting", true, true, model);
		var data = STREAM_RESPONSE.replace("\"prompt_tokens\":1,\"completion_tokens\":2,\"total_tokens\":3",
				"\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15");
		var api = api(req -> Mono.just(sse(data)), model);
		// 与 DynamicModelFactory 相同，Spring AI 只有启用 streamUsage 才会传播末帧累计值。
		var chat = OpenAiChatModel.builder().openAiApi(api)
			.defaultOptions(OpenAiChatOptions.builder().model("fixture").streamUsage(true).build()).build();
		var state = TestFixtures.createStateWith(Map.of(TRACE_THREAD_ID, "stream-accounting", TRACE_USAGE_VERSION,
				model ? UsageMode.MODEL.version : UsageMode.LEGACY.version));
		var flux = publisher(fixture, INTENT_RECOGNITION_NODE,
				() -> Map.of("flux", FluxUtil.createStreamingGeneratorWithMessages(IntentRecognitionNode.class, state,
						text -> Map.of(INTENT_RECOGNITION_NODE_OUTPUT, text), chat.stream(new Prompt("hello")))));
		flux.blockLast(TIMEOUT);
		var node = only(INTENT_RECOGNITION_NODE);
		var child = only("model.chat.stream");
		assertParent(child, node.getSpanContext());
		assertEquals(StatusCode.OK, node.getStatus().getStatusCode());
		var legacy = node.getAttributes().get(AttributeKey.longKey("gen_ai.usage.total_tokens"));
		if (model) {
			assertNull(legacy);
			assertEquals(15L, count(node, "known_total_tokens"));
			assertEquals(0L, count(node, "usage_pending"));
			assertEquals("{\"input\":10,\"output\":5,\"total\":15}", attr(child, "usage_details"));
		}
		else {
			assertEquals(30L, legacy);
			assertNull(attr(child, "usage_details"));
		}
	}

	@Test
	void partialZeroAndMissingUsageAreSeparateAndNeverBecomeSyntheticTotals() {
		var fixture = fixture("coverage", true, true, true);
		var partial = STREAM_RESPONSE.replace("\"prompt_tokens\":1,\"completion_tokens\":2,\"total_tokens\":3",
				"\"prompt_tokens\":0");
		var api = api(req -> Mono.just(sse(partial)), true);
		var missing = api(req -> Mono.just(sse(STREAM_RESPONSE.replace("\"usage\"", "\"omitted\""))), true);
		execute(fixture, INTENT_RECOGNITION_NODE, () -> {
			api.chatCompletionStream(request("zero", true)).blockLast(TIMEOUT);
			missing.chatCompletionStream(request("missing", true)).blockLast(TIMEOUT);
			return Map.of(INTENT_RECOGNITION_NODE_OUTPUT, "result");
		});
		var node = only(INTENT_RECOGNITION_NODE);
		assertEquals(2L, count(node, "model_requests"));
		assertEquals(1L, count(node, "usage_partial"));
		assertEquals(1L, count(node, "usage_unavailable"));
		assertEquals(0L, count(node, "known_input_tokens"));
		assertNull(count(node, "known_output_tokens"));
		assertNull(count(node, "known_total_tokens"));
		assertEquals("partial", attr(node, "metadata.usage_coverage"));
		var calls = spans("model.chat.stream");
		assertEquals("{\"input\":0}", attr(calls.get(0), "usage_details"));
		assertNull(attr(calls.get(1), "usage_details"));
		assertEquals("incomplete", attr(calls.get(1), "metadata.cost_status"));
	}

	private static Long count(SpanData node, String key) {
		return node.getAttributes().get(AttributeKey.longKey("langfuse.observation.metadata." + key));
	}

	@Test
	void structuredBlockInsideSyncNodeAndStreamingChatClientUseTheSameGraphTrace() {
		var fixture = fixture("block-and-stream", true, true);
		var captured = new CopyOnWriteArrayList<Execution>();
		expectChat(captured, null);
		var api = api(req -> Mono.just(sse(STREAM_RESPONSE)));
		var service = llm(api);
		execute(fixture, INTENT_RECOGNITION_NODE, () -> {
			var result = service.callUser("hello", Structured.class).blockLast(TIMEOUT);
			assertEquals(3, result.getMetadata().getUsage().getTotalTokens());
			return Map.of(INTENT_RECOGNITION_NODE_OUTPUT, "blocking caller");
		});
		var flux = publisher(fixture, PLANNER_NODE, () -> Map.of("flux",
				service.callUser("hello").then(Mono.just(GraphResponse.done(Map.of(PLANNER_NODE_OUTPUT, "stream"))))));
		StepVerifier.create(flux).expectNextCount(1).verifyComplete();
		assertParent(only("model.chat"), only(INTENT_RECOGNITION_NODE).getSpanContext());
		assertParent(only("model.chat.stream"), only(PLANNER_NODE).getSpanContext());
		assertEquals("3", attr(only("model.chat.stream"), "metadata.total_tokens"));
		assertNotEquals(Thread.currentThread(), captured.get(0).thread());
		server.verify();
	}

	@Test
	void structuredChatFailureClosesScopeAndPreservesOriginalErrorAtTransport() {
		var fixture = fixture("error", true, true);
		var captured = new CopyOnWriteArrayList<Execution>();
		var original = new IllegalStateException("fixture refused request");
		expectChat(captured, original);
		expectChat(captured, null);
		var api = api(req -> Mono.error(new AssertionError("Unexpected stream")));
		var afterFailure = new AtomicReference<SpanContext>();
		var failing = publisher(fixture, INTENT_RECOGNITION_NODE,
				() -> Map.of("flux", llm(api).call("system", "user", Structured.class)
					.doOnError(error -> afterFailure.set(Span.current().getSpanContext()))));
		StepVerifier.create(failing).expectErrorSatisfies(error -> assertSame(original, error)).verify(TIMEOUT);

		execute(fixture, PLANNER_NODE, () -> {
			api.chatCompletionEntity(request("next", false));
			return Map.of(PLANNER_NODE_OUTPUT, "next");
		});
		var node = only(INTENT_RECOGNITION_NODE);
		assertEquals(StatusCode.ERROR, node.getStatus().getStatusCode());
		assertEquals("fixture refused request",
				node.getEvents().get(0).getAttributes().get(AttributeKey.stringKey("exception.message")));
		assertEquals(node.getSpanContext(), captured.get(0).parent());
		assertFalse(afterFailure.get().isValid());
		var calls = spans("model.chat");
		assertParent(calls.get(0), node.getSpanContext());
		assertEquals(StatusCode.ERROR, calls.get(0).getStatus().getStatusCode());
		assertParent(calls.get(1), only(PLANNER_NODE).getSpanContext());
		server.verify();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void cancelEndsBothSpansAndLateGraphCleanupCannotEndThemAgain(boolean nativeUsage) {
		var fixture = fixture("cancel", true, true, nativeUsage);
		var api = api(req -> Mono.just(ClientResponse.create(HttpStatus.OK)
			.header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
			.body(Flux.concat(Mono.just(org.springframework.core.io.buffer.DefaultDataBufferFactory.sharedInstance
				.wrap(("data: {\"id\":\"partial\",\"model\":\"stream-model\",\"choices\":[{\"index\":0,"
						+ "\"delta\":{\"role\":\"assistant\",\"content\":\"answer\"}}]}\n\n")
					.getBytes(java.nio.charset.StandardCharsets.UTF_8))), Flux.never()))
			.build()), nativeUsage);
		var flux = publisher(fixture, INTENT_RECOGNITION_NODE,
				() -> Map.of("flux", Flux.defer(() -> api.chatCompletionStream(request("cancel", true)))));
		StepVerifier.create(flux, 0).thenRequest(1).expectNextCount(1).thenCancel().verify(TIMEOUT);
		fixture.listener().discardThread(fixture.config().threadId().orElseThrow());
		var node = only(INTENT_RECOGNITION_NODE);
		assertEquals(StatusCode.ERROR, node.getStatus().getStatusCode());
		var model = only("model.chat.stream");
		assertParent(model, node.getSpanContext());
		assertEquals("cancelled", attr(model, "metadata.request_status"));
		assertEquals("agent_runtime", attr(model, "metadata.call_source"));
		assertEquals("unavailable", attr(model, "metadata.usage_status"));
		assertTrue(model.getEndEpochNanos() <= node.getEndEpochNanos());
		if (nativeUsage) {
			assertEquals(1L, count(node, "usage_unavailable"));
			assertEquals(0L, count(node, "usage_pending"));
			assertNull(count(node, "known_total_tokens"));
			assertNull(attr(model, "usage_details"));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void semanticCompletionBeforeCleanupCancelAndRepeatedSubscriptionsHaveSeparateSpans(boolean nativeUsage) {
		var fixture = fixture("repeat", true, true, nativeUsage);
		var api = api(req -> Mono.just(sse(STREAM_RESPONSE)), nativeUsage);
		var flux = publisher(fixture, INTENT_RECOGNITION_NODE,
				() -> Map.of("flux", Flux.defer(() -> api.chatCompletionStream(request("repeat", true)))
					.then(Mono.just(GraphResponse.done(Map.of(INTENT_RECOGNITION_NODE_OUTPUT, "finished"))))));
		// 并行分支 Future 完成后可先收到 after，Publisher 还未订阅。
		fixture.listener().after(INTENT_RECOGNITION_NODE, Map.of(), fixture.config(), 0L);
		assertEquals(List.of(), spans(INTENT_RECOGNITION_NODE));
		StepVerifier.create(flux.take(1)).expectNextCount(1).verifyComplete();
		StepVerifier.create(flux).expectNextCount(1).verifyComplete();

		var nodes = spans(INTENT_RECOGNITION_NODE);
		var models = spans("model.chat.stream");
		assertEquals(2, nodes.size());
		assertEquals(2, models.size());
		assertNotEquals(nodes.get(0).getSpanId(), nodes.get(1).getSpanId());
		for (int i = 0; i < nodes.size(); i++) {
			assertEquals(StatusCode.OK, nodes.get(i).getStatus().getStatusCode());
			assertParent(nodes.get(i), fixture.root().getSpanContext());
			assertParent(models.get(i), nodes.get(i).getSpanContext());
			assertEquals(INTENT_RECOGNITION_NODE, attr(models.get(i), "metadata.agent_node"));
			assertEquals(String.valueOf(i + 1), attr(models.get(i), "metadata.node_attempt"));
			if (nativeUsage) {
				assertEquals(3L, count(nodes.get(i), "known_total_tokens"));
				assertEquals(1L, count(nodes.get(i), "model_requests"));
			}
			else {
				assertEquals("3", attr(models.get(i), "metadata.total_tokens"));
			}
		}
	}

	@Test
	void interruptedRunKeepsPendingSnapshotWhileOtherRunCompletes() {
		// 两次图运行使用同名节点。第一轮在 HTTP 返回前断开，迟到的结果不得改写快照或计入第二轮。
		var first = fixture("interrupted", true, true, true);
		var second = fixture("other", true, true, true);
		var waiting = Sinks.<ClientResponse>one();
		var api = api(req -> waiting.asMono(), true);
		var pending = publisher(first, PLANNER_NODE,
				() -> Map.of("flux", api.chatCompletionStream(request("first", true))));
		var result = pending.count().toFuture();
		first.listener().discardThread("interrupted");
		var interrupted = only(PLANNER_NODE);
		assertEquals(1L, count(interrupted, "usage_pending"));
		assertNull(count(interrupted, "known_total_tokens"));
		var other = api(req -> Mono.just(sse(STREAM_RESPONSE)), true);
		execute(second, PLANNER_NODE, () -> {
			other.chatCompletionStream(request("second", true)).blockLast(TIMEOUT);
			return Map.of(PLANNER_NODE_OUTPUT, "result");
		});
		assertEquals(Sinks.EmitResult.OK, waiting.tryEmitValue(sse(STREAM_RESPONSE)));
		assertTrue(result.join() > 0);
		var completed = spans(PLANNER_NODE).get(1);
		assertNotEquals(interrupted.getTraceId(), completed.getTraceId());
		assertEquals(3L, count(completed, "known_total_tokens"));
		assertEquals(1L, count(completed, "model_requests"));
		assertEquals(1L, count(interrupted, "usage_pending"));
		assertNull(count(interrupted, "known_total_tokens"));
		var calls = spans("model.chat.stream");
		assertEquals(2, calls.size());
		assertParent(calls.get(0), completed.getSpanContext());
		assertParent(calls.get(1), interrupted.getSpanContext());
	}

	@Test
	void emptyPublisherAndBothErrorSignalsEndTheCorrectNode() {
		var fixture = fixture("terminal", true, true);
		var failure = new IllegalArgumentException("original");
		var empty = publisher(fixture, INTENT_RECOGNITION_NODE, () -> Map.of("flux", Flux.empty()));
		StepVerifier.create(empty).verifyComplete();
		var error = publisher(fixture, PLANNER_NODE, () -> Map.of("flux", Mono.error(failure)));
		StepVerifier.create(error).expectErrorSatisfies(actual -> assertSame(failure, actual)).verify(TIMEOUT);
		var inBand = GraphResponse.error(failure);
		var signal = publisher(fixture, "error-as-data", () -> Map.of("flux", Flux.just(inBand)));
		StepVerifier.create(signal).assertNext(actual -> assertSame(inBand, actual)).verifyComplete();
		var listener = fixture.listener();
		String failingNode = "failing-node";
		listener.before(failingNode, Map.of(), fixture.config(), 0L);
		var returned = listener.traceAction(failingNode, state -> {
			throw failure;
		}).apply(new OverAllState(), fixture.config());
		assertSame(failure, returned.handle((result, thrown) -> thrown).join());
		assertEquals("original", only(failingNode).getEvents().get(0).getAttributes()
			.get(AttributeKey.stringKey("exception.message")));
		listener.onError(failingNode, Map.of(), failure, fixture.config());
		listener.after(failingNode, Map.of(), fixture.config(), 0L);
		assertEquals(StatusCode.ERROR, only(failingNode).getStatus().getStatusCode());
		assertEquals(StatusCode.ERROR, only(INTENT_RECOGNITION_NODE).getStatus().getStatusCode());
		assertEquals(StatusCode.ERROR, only(PLANNER_NODE).getStatus().getStatusCode());
		assertEquals("original",
				only("error-as-data").getEvents()
					.get(0)
					.getAttributes()
					.get(AttributeKey.stringKey("exception.message")));
		assertFalse(Span.current().getSpanContext().isValid());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void existingTokenAccumulatorAndFeatureGateArePreserved(boolean enabled) {
		var fixture = fixture("gate", enabled, true);
		execute(fixture, INTENT_RECOGNITION_NODE, () -> {
			assertEquals(enabled, Span.current().getSpanContext().isValid());
			LangfuseService.accumulateTokens(fixture.config().threadId().orElseThrow(), 7, 2);
			return Map.of(INTENT_RECOGNITION_NODE_OUTPUT, "unchanged");
		});
		var span = only(INTENT_RECOGNITION_NODE);
		assertEquals(9L, span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.total_tokens")));
		assertEquals("generation", attr(span, "type"));
		assertEquals(0, spans("model.chat").size());
	}

	@Test
	void disabledLangfuseDoesNotCreateScopesOrNodeSpans() {
		var fixture = fixture("disabled", true, false);
		execute(fixture, INTENT_RECOGNITION_NODE, () -> {
			assertFalse(Span.current().getSpanContext().isValid());
			return Map.of(INTENT_RECOGNITION_NODE_OUTPUT, "unchanged");
		});
		assertEquals(List.of(), exporter.getFinishedSpans());
	}

	@Test
	void reactorResultMapperSubmitsBothHybridBranchesUnderSubscribedNode() {
		// 模拟 EvidenceRecallNode 在异步改写结束后提交两路检索，走真实的向量请求和 HTTP 采集。
		var fixture = fixture("hybrid", true, true);
		server.expect(requestTo(BASE_URL + EMBEDDING_PATH))
			.andRespond(withSuccess(
					"""
							{"model":"embed-model","data":[{"embedding":[0.1],"index":0}],"usage":{"prompt_tokens":2,"total_tokens":2}}
							""",
					MediaType.APPLICATION_JSON));
		var api = api(req -> Mono.error(new AssertionError("Unexpected stream")));
		var vector = mock(VectorStore.class);
		when(vector.similaritySearch(org.mockito.ArgumentMatchers.any(SearchRequest.class))).thenAnswer(call -> {
			api.embeddings(new EmbeddingRequest<>(List.of("query"), "embed-model"));
			return List.of(new Document("hit"));
		});
		var keyword = new AtomicReference<SpanContext>();
		var restored = new AtomicReference<SpanContext>();
		var config = new DataAgentConfiguration();
		var properties = new DataAgentProperties();
		properties.getModelObservability().setEnabled(true);
		var telemetry = new OpenTelemetryConfig();
		config.dbOperationExecutor(properties, telemetry);
		try {
			var retrieval = new AbstractHybridRetrievalStrategy(config.agentTaskExecutor(properties, telemetry), vector,
					(topK, results) -> results[0]) {
				@Override
				public List<Document> getDocumentsByKeywords(HybridSearchRequest request) {
					keyword.set(Span.current().getSpanContext());
					assertEquals(ModelCallSource.EMBEDDING_RUNTIME, ModelCallSource.from(Context.current()));
					return List.of();
				}
			};
			var filters = mock(DynamicFilterService.class);
			when(filters.buildDynamicFilter("1", "term", false))
				.thenReturn(new FilterExpressionBuilder().eq("agentId", "1").build());
			properties.getVectorStore().setEnableHybridSearch(true);
			var queries = new AgentVectorStoreServiceImpl(vector, Optional.of(retrieval), properties, filters,
					mock(MetadataDocumentRetriever.class));
			var output = publisher(fixture, "evidence",
					() -> Map
						.of("flux",
								FluxUtil.createStreamingGenerator(FirstNode.class, new OverAllState(),
										Flux.just(ChatResponseUtil.createPureResponse("query"))
											.publishOn(Schedulers.boundedElastic()),
										Flux.empty(), Flux.empty(), query -> {
											var hits = queries.getDocumentsForAgent("1", query, "term", 1, 0);
											assertEquals(ModelCallSource.AGENT_RUNTIME, ModelCallSource.from(Context.current()));
											return Map.of("hit", hits.get(0).getText());
										})
									.doOnNext(item -> {
										if (item.isDone()) {
											restored.set(Span.current().getSpanContext());
										}
									})));
			var done = (GraphResponse<?>) output.blockLast(TIMEOUT);
			assertEquals(Map.of("hit", "hit"), done.resultValue().orElseThrow());
			var node = only("evidence");
			assertParent(node, fixture.root().getSpanContext());
			assertParent(only("model.embedding"), node.getSpanContext());
			assertEquals("embedding_runtime", attr(only("model.embedding"), "metadata.call_source"));
			assertEquals(node.getSpanContext(), keyword.get());
			assertFalse(restored.get().isValid());
			server.verify();
		}
		finally {
			config.destroy();
		}
	}

	@Test
	void twoNodesQueueDistinctChatsOnOneWorkerAndNestedSubmissionRestoresItsContext() throws Exception {
		// 两个节点都入队后才放行工作线程，排除任务恰好在提交线程运行的假阳性。
		var raw = Executors.newSingleThreadExecutor();
		var callers = Executors.newFixedThreadPool(2);
		var queued = new CountDownLatch(2);
		var release = new CountDownLatch(1);
		var config = new DataAgentConfiguration();
		ReflectionTestUtils.setField(config, "dbOperationExecutor", raw);
		var properties = new DataAgentProperties();
		properties.getModelObservability().setEnabled(true);
		var pool = config.agentTaskExecutor(properties, new OpenTelemetryConfig());
		var left = fixture("queued-left", true, true);
		var right = fixture("queued-right", true, true);
		var threads = new CopyOnWriteArrayList<Thread>();
		server.expect(ExpectedCount.twice(), requestTo(BASE_URL + CHAT_PATH)).andRespond(request -> {
			threads.add(Thread.currentThread());
			var body = ((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString();
			String model = body.contains("left-model") ? "left-model" : "right-model";
			return withSuccess(CHAT_RESPONSE.replace("response-model", model), MediaType.APPLICATION_JSON)
				.createResponse(request);
		});
		var api = api(req -> Mono.error(new AssertionError("Unexpected stream")));
		try {
			var blocked = raw.submit(() -> release.await(5, TimeUnit.SECONDS));
			var a = CompletableFuture.runAsync(() -> queuedChat(left, "left", pool, queued, api), callers);
			var b = CompletableFuture.runAsync(() -> queuedChat(right, "right", pool, queued, api), callers);
			assertTrue(queued.await(5, TimeUnit.SECONDS));
			release.countDown();
			assertTrue(blocked.get());
			CompletableFuture.allOf(a, b).get(5, TimeUnit.SECONDS);
			server.verify();
			assertSame(threads.get(0), threads.get(1));
			assertEquals(2, spans("model.chat").size());
			for (String name : List.of("left", "right")) {
				var node = only(name);
				assertParent(node, (name.equals("left") ? left : right).root().getSpanContext());
				var call = spans("model.chat").stream()
					.filter(s -> (name + "-model").equals(attr(s, "metadata.model_name")))
					.findFirst()
					.orElseThrow();
				assertParent(call, node.getSpanContext());
				assertTrue(call.getEndEpochNanos() <= node.getEndEpochNanos());
			}
			assertFalse(raw.submit(() -> Span.current().getSpanContext().isValid()).get());
		}
		finally {
			release.countDown();
			raw.shutdownNow();
			callers.shutdownNow();
		}
	}

	private void queuedChat(Fixture fixture, String name, ExecutorService pool, CountDownLatch queued,
			UsageObservedOpenAiApi api) {
		execute(fixture, name, () -> {
			var expected = Span.current().getSpanContext();
			var nested = CompletableFuture.supplyAsync(() -> {
				assertEquals(expected, Span.current().getSpanContext());
				return CompletableFuture.runAsync(() -> api.chatCompletionEntity(request(name + "-model", false)),
						pool);
			}, pool);
			queued.countDown();
			nested.join().join();
			return Map.of();
		});
	}

	@Test
	void sandboxCallableInheritsOnlyTheLiveNode() {
		// 只替换沙箱运行器，不启动 Python 进程。复用同一线程检查第二次调用没有节点残留。
		var fixture = fixture("sandbox", true, true);
		var runner = mock(SaaSandboxTaskRunner.class);
		var properties = new CodeExecutorProperties();
		properties.getSandbox().setMaxConcurrency(1);
		var sandbox = new SaaSandboxPythonCodeExecutorService(properties, runner);
		var task = new PythonCodeExecutorService.TaskRequest("pass", "[]", List.of());
		var parents = new CopyOnWriteArrayList<SpanContext>();
		when(runner.run(task)).thenAnswer(call -> {
			parents.add(Span.current().getSpanContext());
			return PythonCodeExecutorService.TaskResponse.success("ok");
		});
		try {
			execute(fixture, "python", () -> {
				assertEquals("ok", sandbox.runTask(task).stdOut());
				return Map.of();
			});
			assertEquals("ok", sandbox.runTask(task).stdOut());
			assertEquals(List.of(only("python").getSpanContext(), SpanContext.getInvalid()), parents);
		}
		finally {
			sandbox.close();
		}
	}

	@Test
	void springAsyncKnowledgeEventsNeverBorrowNodeEvenFromReactorOrOnFailure() throws Exception {
		// 使用真实 @EnableAsync、具名执行器及事务后监听器代理，事务提交本身不依赖数据库。
		var mapper = mock(AgentKnowledgeMapper.class);
		var manager = mock(AgentKnowledgeResourceManager.class);
		var completed = new CountDownLatch(3);
		var seen = new java.util.concurrent.ConcurrentHashMap<Integer, EmbeddingStatus>();
		var workers = new CopyOnWriteArrayList<Thread>();
		var release = new CountDownLatch(1);
		server.expect(ExpectedCount.twice(), requestTo(BASE_URL + EMBEDDING_PATH)).andRespond(withSuccess("""
				{"model":"offline","data":[{"embedding":[0.2],"index":0}],"usage":{"prompt_tokens":1,"total_tokens":1}}
				""", MediaType.APPLICATION_JSON));
		var api = api(req -> Mono.error(new AssertionError("Unexpected stream")));
		when(mapper.selectById(any())).thenAnswer(invocation -> {
			var row = new AgentKnowledge();
			row.setId(invocation.getArgument(0));
			return row;
		});
		when(mapper.update(any())).thenAnswer(invocation -> {
			AgentKnowledge row = invocation.getArgument(0);
			if (row.getEmbeddingStatus() != EmbeddingStatus.PROCESSING) {
				seen.put(row.getId(), row.getEmbeddingStatus());
				completed.countDown();
			}
			return 1;
		});
		doAnswer(invocation -> {
			workers.add(Thread.currentThread());
			assertTrue(release.await(5, TimeUnit.SECONDS));
			if (invocation.<AgentKnowledge>getArgument(0).getId() == 1) {
				throw new IllegalStateException("offline failure");
			}
			api.embeddings(new EmbeddingRequest<>(List.of("offline"), "offline"));
			return null;
		}).when(manager).doEmbedingToVectorStore(any());
		try (var app = new AnnotationConfigApplicationContext()) {
			TestPropertyValues
				.of("spring.ai.alibaba.data-agent.model-observability.enabled=true",
						"spring.ai.alibaba.data-agent.checkpoint.type=memory")
				.applyTo(app);
			app.getBeanFactory().registerSingleton("telemetry", new OpenTelemetryConfig());
			app.getBeanFactory().registerSingleton("mapper", mapper);
			app.getBeanFactory().registerSingleton("manager", manager);
			app.register(DataAgentConfiguration.class, AgentKnowledgeEventListener.class, PoolBindings.class);
			// 只初始化受测的配置和监听器，避免创建无关的模型及存储服务。
			app.addBeanFactoryPostProcessor(factory -> {
				for (String name : factory.getBeanDefinitionNames()) {
					factory.getBeanDefinition(name).setLazyInit(true);
				}
			});
			app.refresh();
			var bindings = app.getBean(PoolBindings.class);
			assertSame(app.getBean("agentTaskExecutor"), bindings.agent());
			assertSame(app.getBean("dbOperationExecutor"), bindings.background());
			assertNotEquals(bindings.agent(), bindings.background());
			var events = app.getBean(AgentKnowledgeEventListener.class);
			var caller = Thread.currentThread();
			events.handleEmbeddingEvent(new AgentKnowledgeEmbeddingEvent(this, 1, "token"));
			execute(fixture("async-sync", true, true), INTENT_RECOGNITION_NODE, () -> {
				events.handleEmbeddingEvent(new AgentKnowledgeEmbeddingEvent(this, 2, "token"));
				return Map.of(INTENT_RECOGNITION_NODE_OUTPUT, "submitted");
			});
			publisher(fixture("async-reactor", true, true), PLANNER_NODE,
					() -> Map.of("flux", FluxUtil.createStreamingGenerator(FirstNode.class, new OverAllState(),
							Flux.just(ChatResponseUtil.createPureResponse("query")).publishOn(Schedulers.parallel()),
							Flux.empty(), Flux.empty(), query -> {
								assertTrue(Span.current().isRecording());
								events.handleEmbeddingEvent(new AgentKnowledgeEmbeddingEvent(this, 3, "token"));
								return Map.of(PLANNER_NODE_OUTPUT, "submitted");
							})))
				.blockLast(TIMEOUT);
			release.countDown();
			assertEquals(StatusCode.OK, only(PLANNER_NODE).getStatus().getStatusCode());
			assertEquals(StatusCode.OK, only(INTENT_RECOGNITION_NODE).getStatus().getStatusCode());
			assertTrue(completed.await(5, TimeUnit.SECONDS));
			assertFalse(workers.contains(caller));
			assertEquals(Map.of(1, EmbeddingStatus.FAILED, 2, EmbeddingStatus.COMPLETED, 3, EmbeddingStatus.COMPLETED),
					seen);
			server.verify();
			var calls = spans("model.embedding");
			assertEquals(2, calls.size());
			assertEquals(2, calls.stream().map(SpanData::getTraceId).distinct().count());
			calls.forEach(span -> assertFalse(span.getParentSpanContext().isValid()));
			calls.forEach(span -> assertEquals("offline_indexing", attr(span, "metadata.call_source")));
		}
		finally {
			release.countDown();
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void schemaToolRoundsSwitchToEmbeddingThenRestoreChatSource(boolean enabled) {
		// 由真实 Spring AI 工具循环触发检索，验证两轮 Chat 与中间 Embedding 各一笔。
		var fixture = fixture("tools", true, true);
		server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(withSuccess("""
				{"id":"t","model":"model","choices":[{"index":0,"finish_reason":"tool_calls","message":{
				"role":"assistant","tool_calls":[{"id":"r","type":"function","function":{
				"name":"retrieve_schema","arguments":"{\\"query\\":\\"orders\\"}"}}]}}]}
				""", MediaType.APPLICATION_JSON));
		server.expect(requestTo(BASE_URL + EMBEDDING_PATH)).andRespond(withSuccess("""
				{"model":"model","data":[{"embedding":[0.5],"index":0}]}
				""", MediaType.APPLICATION_JSON));
		server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(withSuccess("""
				{"id":"t2","model":"model","choices":[{"index":0,"finish_reason":"stop",
				"message":{"role":"assistant","content":"{\\"tables\\":[\\"orders\\"]}"}}]}
				""", MediaType.APPLICATION_JSON));
		var api = api(req -> Mono.error(new AssertionError("Unexpected stream")));
		var registry = mock(AiModelRegistry.class);
		when(registry.getChatClient()).thenReturn(ChatClient.create(OpenAiChatModel.builder().openAiApi(api).build()));
		var store = mock(VectorStore.class);
		when(store.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
			api.embeddings(new EmbeddingRequest<>(List.of("orders"), "model"));
			return List.of();
		});
		var metadata = mock(MetadataDocumentRetriever.class);
		when(metadata.find(org.mockito.ArgumentMatchers.eq(store), any(), org.mockito.ArgumentMatchers.anyInt()))
			.thenReturn(List.of(new Document("orders", Map.of("name", "orders"))));
		var props = new DataAgentProperties();
		props.getModelObservability().setEnabled(true);
		props.getModelObservability().setSchemaToolsEnabled(enabled);
		var vectors = new AgentVectorStoreServiceImpl(store, Optional.empty(), props, mock(DynamicFilterService.class), metadata);
		var agent = new SchemaCompletionAgent(registry, mock(SchemaService.class), vectors, mock(DatabaseUtil.class), props);
		var request = SchemaLinkRequest.builder().agentId("1").datasourceId(1).canonicalQuery("orders").build();
		execute(fixture, "completion", () -> {
			assertEquals(List.of("orders"), agent.complete(request, List.of(), List.of()));
			return Map.of("tables", "orders");
		});
		server.verify();
		var calls = exporter.getFinishedSpans().stream().filter(s -> s.getName().startsWith("model.")).toList();
		assertEquals(List.of("agent_runtime", "embedding_runtime", "agent_runtime"),
				calls.stream().map(s -> attr(s, "metadata.call_source")).toList());
		calls.forEach(span -> assertParent(span, only("completion").getSpanContext()));
		if (enabled) {
			var tool = only("schema.tool");
			assertParent(tool, calls.get(0).getSpanContext());
			assertEquals("retrieve_schema", attr(tool, "metadata.tool_name"));
			assertEquals("success", attr(tool, "metadata.tool_status"));
			assertEquals("accepted", attr(tool, "metadata.result_delivery"));
			assertEquals(calls.get(2).getSpanId(), attr(tool, "metadata.receiver_model_call_id"));
			assertEquals(1L, count(only("schema.completion"), "tool_success"));
		}
		else {
			assertTrue(spans("schema.tool").isEmpty());
			assertTrue(spans("schema.completion").isEmpty());
			assertNull(attr(calls.get(0), "metadata.model_round"));
		}
	}

	private SchemaCompletionAgent completionAgent(DatabaseUtil database, SchemaService schema, boolean enabled) {
		var registry = mock(AiModelRegistry.class);
		var api = api(req -> Mono.error(new AssertionError("unexpected stream")), true);
		when(registry.getChatClient()).thenReturn(ChatClient.create(OpenAiChatModel.builder().openAiApi(api).build()));
		var vectors = mock(AgentVectorStoreService.class);
		when(vectors.getDocumentsOnlyByFilter(any(), any())).thenReturn(List.of(new Document("ok", Map.of("name", "orders"))));
		var properties = new DataAgentProperties();
		properties.getModelObservability().setEnabled(true);
		properties.getModelObservability().setSchemaToolsEnabled(enabled);
		return new SchemaCompletionAgent(registry, schema, vectors, database, properties);
	}

	private void complete(Fixture run, SchemaCompletionAgent agent, String expected) {
		var request = SchemaLinkRequest.builder().agentId("1").datasourceId(1).canonicalQuery("question").build();
		execute(run, "completion", () -> {
			assertEquals(List.of(expected), agent.complete(request, List.of(), List.of("warm")));
			return Map.of("tables", expected);
		});
	}

	private static String proposal(String id, String name, String arguments) throws Exception {
		return JsonUtil.getObjectMapper().writeValueAsString(Map.of("id", id, "type", "function", "function",
				Map.of("name", name, "arguments", arguments)));
	}

	private static String tools(String... proposals) {
		return """
				{"id":"turn","model":"model","choices":[{"index":0,"finish_reason":"tool_calls","message":{
				"role":"assistant","tool_calls":[%s]}}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}
				""".formatted(String.join(",", proposals));
	}

	private static String answer(boolean valid) {
		return """
				{"id":"answer","model":"model","choices":[{"index":0,"finish_reason":"stop","message":{
				"role":"assistant","content":"%s"}}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}
				""".formatted(valid ? "{\\\"tables\\\":[\\\"orders\\\"]}" : "no tables");
	}

	private void respond(String response) {
		server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
	}

	private static boolean flag(SpanData span, String name) {
		return span.getAttributes().get(AttributeKey.booleanKey("langfuse.observation.metadata." + name));
	}

	@Test
	void multipleToolsAndRoundsLinkOnlyToTheirOwnChatAndNeverExportContents() throws Exception {
		var db = mock(DatabaseUtil.class);
		var accessor = mock(Accessor.class);
		when(db.getAgentDbConfig(1L)).thenReturn(DbConfigBO.builder().dialectType("mysql").build());
		when(db.getAgentAccessor(1L)).thenReturn(accessor);
		when(accessor.executeSqlAndReturnObject(any(), any())).thenReturn(ResultSetBO.builder()
			.column(List.of("value")).data(List.of(Map.of("value", "PRIVATE_SAMPLE"))).build());
		respond(tools(proposal("PRIVATE_ID", "explore_schema", "{\"sql\":\"SELECT 'PRIVATE_SQL'\"}"),
				proposal("other", "explore_schema", "{\"sql\":\"DELETE FROM PRIVATE_TABLE\"}")));
		respond(tools(proposal("third", "expand_family", "{\"familyId\":\"PRIVATE_PARAM\"}")));
		// 只在模拟供应商请求体中核对工具协议，遥测中不能出现这些内容。
		server.expect(requestTo(BASE_URL + CHAT_PATH)).andExpect(request -> {
			var messages = JsonUtil.getObjectMapper().readTree(
					((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString()).get("messages");
			var results = new java.util.LinkedHashMap<String, String>();
			messages.forEach(message -> {
				if ("tool".equals(message.path("role").asText())) {
					results.put(message.get("tool_call_id").asText(), message.get("content").asText());
				}
			});
			assertEquals(List.of("PRIVATE_ID", "other", "third"), List.copyOf(results.keySet()));
			assertTrue(results.get("PRIVATE_ID").contains("PRIVATE_SAMPLE"));
			assertTrue(results.get("other").contains("只允许执行一条 SELECT"));
		}).andRespond(withSuccess(answer(true), MediaType.APPLICATION_JSON));
		complete(fixture("schema-tool-run", true, true, true), completionAgent(db, mock(SchemaService.class), true), "orders");
		server.verify();
		verify(accessor, times(1)).executeSqlAndReturnObject(any(), any());
		var chat = spans("model.chat");
		var tools = spans("schema.tool");
		assertEquals(3, chat.size());
		assertEquals(3, tools.size());
		assertEquals(List.of("success", "rejected", "success"),
				tools.stream().map(tool -> attr(tool, "metadata.tool_status")).toList());
		assertEquals(3, tools.stream().map(tool -> attr(tool, "metadata.tool_call_id_sha256")).distinct().count());
		for (int i = 0; i < 3; i++) {
			var tool = tools.get(i);
			int round = i == 2 ? 1 : 0;
			assertParent(tool, chat.get(round).getSpanContext());
			assertEquals(chat.get(round).getSpanId(), attr(tool, "metadata.model_call_id"));
			assertEquals(chat.get(round + 1).getSpanId(), attr(tool, "metadata.receiver_model_call_id"));
			assertEquals("accepted", attr(tool, "metadata.result_delivery"));
			assertEquals(round + 1L, count(tool, "model_round"));
			assertTrue(flag(tool, "proposed"));
			assertTrue(flag(tool, "callback_started"));
			assertEquals(i != 1, flag(tool, "executed"));
			assertEquals("tool", attr(tool, "type"));
			assertNull(attr(tool, "usage_details"));
			assertEquals("schema-tool-run", attr(tool, "metadata.graph_run_id"));
			assertEquals("completion", attr(tool, "metadata.agent_node"));
			assertEquals("1", attr(tool, "metadata.node_attempt"));
		}
		assertEquals(2, chat.get(0).getEvents().stream().filter(e -> e.getName().equals("tool.proposed")).count());
		assertEquals(45L, count(only("completion"), "known_total_tokens"));
		var summary = only("schema.completion");
		assertParent(summary, only("completion").getSpanContext());
		assertEquals(3L, count(summary, "tool_proposed"));
		assertEquals(2L, count(summary, "tool_executed"));
		assertEquals(1L, count(summary, "tool_rejected"));
		assertEquals(3L, count(summary, "tool_results_accepted"));
		assertFalse(flag(summary, "warm_fallback"));
		long total = count(tools.get(0), "execution_ns") + count(tools.get(2), "execution_ns");
		assertEquals(total, count(summary, "tool_execution_ns"));
		assertEquals(total / 2, count(summary, "tool_average_ns"));
		for (var span : exporter.getFinishedSpans()) {
			assertFalse((span.getAttributes().toString() + span.getEvents() + span.getStatus()).contains("PRIVATE_"));
		}
	}

	@Test
	void sixthCallbackIsRejectedWithoutExecutingAnotherQuery() throws Exception {
		var schema = mock(SchemaService.class);
		String[] proposals = new String[6];
		for (int i = 0; i < proposals.length; i++) {
			proposals[i] = proposal("same-name-" + i, "describe_tables", "{\"tableNames\":[\"missing\"]}");
		}
		respond(tools(proposals));
		respond(answer(true));
		complete(fixture("budget", true, true, true), completionAgent(mock(DatabaseUtil.class), schema, true), "orders");
		server.verify();
		verify(schema, times(5)).getColumnDocumentsByTableName(1, List.of("missing"));
		var summary = only("schema.completion");
		assertEquals(6L, count(summary, "tool_proposed"));
		assertEquals(5L, count(summary, "tool_executed"));
		assertEquals(5L, count(summary, "tool_failed"));
		assertEquals(1L, count(summary, "tool_budget_exceeded"));
		var last = spans("schema.tool").get(5);
		assertEquals("budget_exceeded", attr(last, "metadata.tool_status"));
		assertFalse(flag(last, "executed"));
		assertNull(count(last, "execution_ns"));
		assertEquals("accepted", attr(last, "metadata.result_delivery"));
	}

	@ParameterizedTest
	@ValueSource(strings = { "unavailable", "business_error", "exception", "cancelled" })
	void sqlFailuresAndFallbackStayDistinct(String status) throws Exception {
		var db = mock(DatabaseUtil.class);
		var accessor = mock(Accessor.class);
		if (!status.equals("unavailable")) {
			when(db.getAgentDbConfig(1L)).thenReturn(DbConfigBO.builder().dialectType("mysql").build());
			when(db.getAgentAccessor(1L)).thenReturn(accessor);
			switch (status) {
				case "business_error" -> when(accessor.executeSqlAndReturnObject(any(), any()))
					.thenReturn(ResultSetBO.builder().errorMsg("PRIVATE_ERROR").build());
				case "exception" -> when(accessor.executeSqlAndReturnObject(any(), any()))
					.thenThrow(new IllegalStateException("PRIVATE_KEY"));
				case "cancelled" -> when(accessor.executeSqlAndReturnObject(any(), any()))
					.thenThrow(new java.util.concurrent.CancellationException("PRIVATE_CANCEL"));
			}
		}
		respond(tools(proposal("sql", "verify_schema", "{\"sql\":\"SELECT 1\"}")));
		respond(answer(false));
		complete(fixture("fallback", true, true, true), completionAgent(db, mock(SchemaService.class), true), "warm");
		server.verify();
		var tool = only("schema.tool");
		assertEquals(status, attr(tool, "metadata.tool_status"));
		assertEquals("accepted", attr(tool, "metadata.result_delivery"));
		assertEquals(!status.equals("unavailable"), flag(tool, "executed"));
		assertEquals(StatusCode.ERROR, tool.getStatus().getStatusCode());
		assertFalse((tool.getAttributes().toString() + tool.getEvents() + tool.getStatus()).contains("PRIVATE_"));
		var summary = only("schema.completion");
		assertTrue(flag(summary, "warm_fallback"));
		assertEquals("no_valid_tables", attr(summary, "metadata.completion_status"));
		assertEquals(1L, count(summary, "tool_failed"));
	}

	@Test
	void concurrentSchemaToolsWithSameProviderIdRemainInTheirOwnRunAndAttempt() throws Exception {
		var left = fixture("left-tools", true, true, true);
		var right = fixture("right-tools", true, true, true);
		execute(left, "completion", () -> Map.of("first", "done"));
		var barrier = new java.util.concurrent.CyclicBarrier(2);
		var schema = mock(SchemaService.class);
		when(schema.getColumnDocumentsByTableName(1, List.of("orders"))).thenAnswer(invocation -> {
			barrier.await(5, TimeUnit.SECONDS);
			return List.of(new Document("col", Map.of("name", "amount", "tableName", "orders")));
		});
		var agent = completionAgent(mock(DatabaseUtil.class), schema, true);
		String proposals = tools(proposal("same-id", "describe_tables", "{\"tableNames\":[\"orders\"]}"));
		respond(proposals);
		respond(proposals);
		respond(answer(true));
		respond(answer(true));
		var pool = Executors.newFixedThreadPool(2);
		try {
			var a = pool.submit(() -> complete(left, agent, "orders"));
			var b = pool.submit(() -> complete(right, agent, "orders"));
			a.get(10, TimeUnit.SECONDS);
			b.get(10, TimeUnit.SECONDS);
		}
		finally {
			pool.shutdownNow();
		}
		server.verify();
		var tools = spans("schema.tool");
		assertEquals(2, tools.size());
		assertNotEquals(tools.get(0).getTraceId(), tools.get(1).getTraceId());
		assertEquals(2, spans("schema.completion").size());
		for (var tool : tools) {
			boolean first = tool.getTraceId().equals(left.root().getSpanContext().getTraceId());
			assertEquals((first ? left : right).root().getSpanContext().getTraceId(), tool.getTraceId());
			assertEquals(first ? "left-tools" : "right-tools", attr(tool, "metadata.graph_run_id"));
			assertEquals(first ? "2" : "1", attr(tool, "metadata.node_attempt"));
			var models = spans("model.chat").stream().filter(m -> m.getTraceId().equals(tool.getTraceId())).toList();
			assertEquals(2, models.size());
			assertParent(tool, models.get(0).getSpanContext());
			assertEquals(models.get(1).getSpanId(), attr(tool, "metadata.receiver_model_call_id"));
			assertEquals("accepted", attr(tool, "metadata.result_delivery"));
			assertEquals("success", attr(tool, "metadata.tool_status"));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void malformedToolJsonIsRejectedBeforeSchemaAccess(boolean enabled) throws Exception {
		// Spring AI 在反序列化参数时直接抛错，不产生第二轮请求。开关两侧都应回退。
		var schema = mock(SchemaService.class);
		respond(tools(proposal("bad-json", "describe_tables", "{not-json")));
		complete(fixture("invalid", true, true, true), completionAgent(mock(DatabaseUtil.class), schema, enabled), "warm");
		server.verify();
		org.mockito.Mockito.verifyNoInteractions(schema);
		assertEquals(1, spans("model.chat").size());
		if (!enabled) {
			assertTrue(spans("schema.tool").isEmpty());
			assertTrue(spans("schema.completion").isEmpty());
			return;
		}
		var tool = only("schema.tool");
		assertEquals("rejected", attr(tool, "metadata.tool_status"));
		assertTrue(flag(tool, "callback_started"));
		assertFalse(flag(tool, "executed"));
		assertEquals("not_observed", attr(tool, "metadata.result_delivery"));
		assertTrue(flag(only("schema.completion"), "warm_fallback"));
		assertEquals("exception", attr(only("schema.completion"), "metadata.completion_status"));
	}

	@Test
	void frameworkErrorMessageCanBeReturnedEvenWhenCallbackThrows() throws Exception {
		var schema = mock(SchemaService.class);
		when(schema.getColumnDocumentsByTableName(1, List.of("orders")))
			.thenThrow(new IllegalStateException("PRIVATE_CALLBACK_FAILURE"));
		respond(tools(proposal("broken", "describe_tables", "{\"tableNames\":[\"orders\"]}")));
		server.expect(requestTo(BASE_URL + CHAT_PATH)).andExpect(request -> {
			var messages = JsonUtil.getObjectMapper().readTree(
					((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString()).get("messages");
			var error = messages.get(messages.size() - 1);
			assertEquals("tool", error.path("role").asText());
			assertEquals("broken", error.path("tool_call_id").asText());
			assertTrue(error.path("content").asText().contains("PRIVATE_CALLBACK_FAILURE"));
		}).andRespond(withSuccess(answer(true), MediaType.APPLICATION_JSON));
		complete(fixture("processed", true, true, true), completionAgent(mock(DatabaseUtil.class), schema, true), "orders");
		server.verify();
		var tool = only("schema.tool");
		assertEquals("exception", attr(tool, "metadata.tool_status"));
		assertEquals("accepted", attr(tool, "metadata.result_delivery"));
		assertEquals("framework_error", attr(tool, "metadata.result_kind"));
		assertFalse((tool.getAttributes().toString() + tool.getEvents()).contains("PRIVATE_CALLBACK_FAILURE"));
		assertFalse(flag(only("schema.completion"), "warm_fallback"));
	}

	@Test
	void sqlConnectionFailureIsDistinctFromQueryException() throws Exception {
		var db = mock(DatabaseUtil.class);
		var accessor = mock(Accessor.class);
		when(db.getAgentDbConfig(1L)).thenReturn(DbConfigBO.builder().dialectType("mysql").build());
		when(db.getAgentAccessor(1L)).thenReturn(accessor);
		when(accessor.executeSqlAndReturnObject(any(), any()))
			.thenThrow(new java.sql.SQLTransientConnectionException("PRIVATE_CONNECTION"));
		respond(tools(proposal("db", "verify_schema", "{\"sql\":\"SELECT 1\"}")));
		respond(answer(false));
		complete(fixture("db-unavailable", true, true, true), completionAgent(db, mock(SchemaService.class), true), "warm");
		server.verify();
		var tool = only("schema.tool");
		assertTrue(flag(tool, "executed"));
		assertEquals("unavailable", attr(tool, "metadata.tool_status"));
		assertEquals("accepted", attr(tool, "metadata.result_delivery"));
	}

	@Test
	void retryingResultDeliveryDoesNotRepeatToolExecution() throws Exception {
		respond(tools(proposal("once", "expand_family", "{\"familyId\":\"orders\"}")));
		server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withStatus(HttpStatus.SERVICE_UNAVAILABLE));
		respond(answer(true));
		complete(fixture("retry-tool", true, true, true),
				completionAgent(mock(DatabaseUtil.class), mock(SchemaService.class), true), "orders");
		server.verify();
		var models = spans("model.chat");
		assertEquals(3, models.size());
		assertEquals(List.of(1L, 2L, 2L), models.stream().map(s -> count(s, "model_round")).toList());
		assertEquals("error", attr(models.get(1), "metadata.request_status"));
		var tool = only("schema.tool");
		assertParent(tool, models.get(0).getSpanContext());
		assertEquals("accepted", attr(tool, "metadata.result_delivery"));
		assertEquals(models.get(2).getSpanId(), attr(tool, "metadata.receiver_model_call_id"));
		assertEquals(1L, count(only("schema.completion"), "tool_results_accepted"));
		assertEquals(1L, count(only("schema.completion"), "tool_executed"));
		assertEquals(3L, count(only("completion"), "model_requests"));
		assertEquals(30L, count(only("completion"), "known_total_tokens"));
	}

	@Test
	void failedFollowUpDoesNotClaimDeliveryOrRepeatTheTool() throws Exception {
		respond(tools(proposal("lost", "expand_family", "{\"familyId\":\"orders\"}")));
		server.expect(requestTo(BASE_URL + CHAT_PATH))
			.andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest());
		complete(fixture("not-accepted", true, true, true),
				completionAgent(mock(DatabaseUtil.class), mock(SchemaService.class), true), "warm");
		server.verify();
		var tool = only("schema.tool");
		assertEquals("success", attr(tool, "metadata.tool_status"));
		assertEquals("unconfirmed", attr(tool, "metadata.result_delivery"));
		assertEquals(0L, count(only("schema.completion"), "tool_results_accepted"));
		assertEquals(1L, count(only("schema.completion"), "tool_executed"));
		assertTrue(flag(only("schema.completion"), "warm_fallback"));
	}

	@Test
	void unresolvedProposalIsNotAnExecutionOrDelivery() throws Exception {
		respond(tools(proposal("x", "PRIVATE_UNREGISTERED", "{}")));
		complete(fixture("unresolved", true, true, true),
				completionAgent(mock(DatabaseUtil.class), mock(SchemaService.class), true), "warm");
		server.verify();
		var tool = only("schema.tool");
		assertEquals("unregistered", attr(tool, "metadata.tool_name"));
		assertEquals("proposed", attr(tool, "metadata.tool_status"));
		assertFalse(flag(tool, "callback_started"));
		assertFalse(flag(tool, "executed"));
		assertEquals("not_observed", attr(tool, "metadata.result_delivery"));
		assertEquals("exception", attr(only("schema.completion"), "metadata.completion_status"));
		assertEquals(0L, count(only("schema.completion"), "tool_executed"));
	}

	@Test
	void jsonRepairAndRootlessGraphKeepSourceWithoutFabricatingNode() {
		var fixture = fixture("repair", true, true);
		var api = api(req -> Mono.just(sse(STREAM_RESPONSE.replace("answer", "{\\\"answer\\\":\\\"ok\\\"}"))));
		var llm = llm(api);
		var repair = new JsonParseUtil(llm);
		execute(fixture, "repair-node", () -> {
			assertEquals(new Structured("ok"), repair.tryConvertToObject("broken", Structured.class));
			return Map.of("result", "ok");
		});
		var repaired = only("model.chat.stream");
		assertEquals("agent_runtime", attr(repaired, "metadata.call_source"));
		assertParent(repaired, only("repair-node").getSpanContext());
		// MCP 无根执行和随后直接调用同一个 API：前者有用途，后者无归属。
		var config = RunnableConfig.builder().threadId("no-graph-root").build();
		var result = fixture.listener().traceAction("untracked", state -> Map.of("flux",
				llm.callUser("model").subscribeOn(Schedulers.boundedElastic()))).apply(new OverAllState(), config).join();
		((Flux<?>) result.get("flux")).blockLast(TIMEOUT);
		api.chatCompletionStream(request("model", true)).blockLast(TIMEOUT);
		var calls = spans("model.chat.stream");
		assertEquals(3, calls.size());
		assertEquals("agent_runtime", attr(calls.get(1), "metadata.call_source"));
		assertFalse(calls.get(1).getParentSpanContext().isValid());
		assertEquals("unknown", attr(calls.get(2), "metadata.call_source"));
		assertFalse(calls.get(2).getParentSpanContext().isValid());
		assertTrue(spans("untracked").isEmpty());
	}

	@Test
	void rootlessGraphKeepsSourceForStructuredBlockingCallOnWorker() {
		var fixture = fixture("structured-rootless", true, true);
		expectChat(new CopyOnWriteArrayList<>(), null);
		var llm = llm(api(req -> Mono.error(new AssertionError("Unexpected stream"))));
		var config = RunnableConfig.builder().threadId("no-root").build();
		fixture.listener().traceAction("no-node", state -> {
			llm.callUser("structured", Structured.class).blockLast(TIMEOUT);
			return Map.of();
		}).apply(new OverAllState(), config).join();
		server.verify();
		var call = only("model.chat");
		assertEquals("agent_runtime", attr(call, "metadata.call_source"));
		assertFalse(call.getParentSpanContext().isValid());
		org.junit.jupiter.api.Assertions.assertNull(attr(call, "metadata.agent_node"));
	}

	@Test
	void sourceKeysAreTypedAndAnExceptionalScopeRestoresTheCaller() {
		assertEquals(List.of("agent_runtime", "background_summary", "session_title", "embedding_runtime",
				"offline_indexing", "admin_connectivity_test", "unknown"),
				java.util.Arrays.stream(ModelCallSource.values()).map(ModelCallSource::value).toList());
		// 同名字符串键不能冒充业务枚举，异常退出也要恢复提交者的来源。
		var foreign = Context.root().with(io.opentelemetry.context.ContextKey.named("data-agent-call-source"), "fake");
		assertEquals(ModelCallSource.UNKNOWN, ModelCallSource.from(foreign));
		try (var online = ModelCallSource.AGENT_RUNTIME.open()) {
			assertThrows(IllegalStateException.class, () -> {
				try (var query = ModelCallSource.vectorQuery()) {
					assertEquals(ModelCallSource.EMBEDDING_RUNTIME, ModelCallSource.from(Context.current()));
					throw new IllegalStateException("query failed");
				}
			});
			assertEquals(ModelCallSource.AGENT_RUNTIME, ModelCallSource.from(Context.current()));
		}
		assertEquals(ModelCallSource.UNKNOWN, ModelCallSource.from(Context.current()));
	}

	@Test
	void fineSelectRepairsJsonFromCompletionCallbackUnderSubscribedNode() {
		// 首轮选表返回非法 JSON，跨线程完成后修复请求仍必须挂到同一节点。
		var fixture = fixture("selection", true, true);
		var count = new AtomicInteger();
		var llm = llm(api(req -> Mono.just(sse(STREAM_RESPONSE.replace("answer",
				count.getAndIncrement() == 0 ? "invalid" : "[]")))));
		var service = new Nl2SqlServiceImpl(llm, new JsonParseUtil(llm));
		var schema = new SchemaDTO();
		schema.setTable(new java.util.ArrayList<>());
		var result = new AtomicReference<SchemaDTO>();
		publisher(fixture, "select", () -> Map.of("flux", service.fineSelect(schema, "query", "", null, null,
				result::set).subscribeOn(Schedulers.boundedElastic()))).blockLast(TIMEOUT);
		assertSame(schema, result.get());
		assertEquals(2, count.get());
		assertEquals(2, spans("model.chat.stream").size());
		for (var call : spans("model.chat.stream")) {
			assertEquals("agent_runtime", attr(call, "metadata.call_source"));
			assertParent(call, only("select").getSpanContext());
		}
	}

	@Test
	void concurrentChatQueryAndIndexShareWorkerWithoutSharingSourceOrParent() throws Exception {
		// 两个节点同时存活，工作线程依次执行两笔在线请求和一笔离线写入。
		var chat = fixture("chat-run", true, true);
		var query = fixture("query-run", true, true);
		server.expect(ExpectedCount.times(3), request -> assertEquals("model.example.invalid", request.getURI().getHost()))
			.andRespond(request -> withSuccess(CHAT_PATH.equals(request.getURI().getPath()) ? CHAT_RESPONSE : """
					{"model":"same","data":[{"embedding":[0.5],"index":0}]}
					""", MediaType.APPLICATION_JSON).createResponse(request));
		var api = api(req -> Mono.error(new AssertionError("Unexpected stream")));
		var store = mock(VectorStore.class);
		when(store.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
			api.embeddings(new EmbeddingRequest<>(List.of("query"), "same"));
			return List.of();
		});
		doAnswer(inv -> {
			api.embeddings(new EmbeddingRequest<>(List.of("write"), "same"));
			return null;
		}).when(store).add(org.mockito.ArgumentMatchers.anyList());
		var vectors = new AgentVectorStoreServiceImpl(store, Optional.empty(), new DataAgentProperties(),
				mock(DynamicFilterService.class), mock(MetadataDocumentRetriever.class));
		var raw = Executors.newSingleThreadExecutor();
		var pool = Context.taskWrapping(raw);
		var callers = Executors.newFixedThreadPool(2);
		var release = new CountDownLatch(1);
		var queued = new CountDownLatch(2);
		try {
			var blocker = raw.submit(() -> release.await(5, TimeUnit.SECONDS));
			var first = CompletableFuture.runAsync(() -> execute(chat, "chat-node", () -> {
				var future = CompletableFuture.runAsync(() -> api.chatCompletionEntity(request("same", false)), pool);
				queued.countDown();
				future.join();
				return Map.of();
			}), callers);
			var second = CompletableFuture.runAsync(() -> execute(query, "query-node", () -> {
				var filter = new FilterExpressionBuilder().eq("agentId", "1").build();
				var future = CompletableFuture.runAsync(() -> vectors.similaritySearch("query", filter, 1, 0), pool);
				queued.countDown();
				future.join();
				return Map.of();
			}), callers);
			assertTrue(queued.await(5, TimeUnit.SECONDS));
			var write = CompletableFuture.runAsync(() -> vectors.addDocuments("1",
					List.of(new Document("index", Map.of("agentId", "1")))), Context.root().wrap(raw));
			release.countDown();
			assertTrue(blocker.get(5, TimeUnit.SECONDS));
			CompletableFuture.allOf(first, second, write).get(5, TimeUnit.SECONDS);
			server.verify();
			assertEquals("agent_runtime", attr(only("model.chat"), "metadata.call_source"));
			assertParent(only("model.chat"), only("chat-node").getSpanContext());
			var calls = spans("model.embedding");
			assertEquals(List.of("embedding_runtime", "offline_indexing"),
					calls.stream().map(c -> attr(c, "metadata.call_source")).toList());
			assertParent(calls.get(0), only("query-node").getSpanContext());
			assertFalse(calls.get(1).getParentSpanContext().isValid());
			var restored = raw.submit(Context::current).get(5, TimeUnit.SECONDS);
			assertEquals(ModelCallSource.UNKNOWN, ModelCallSource.from(restored));
			assertFalse(Span.fromContext(restored).getSpanContext().isValid());
		}
		finally {
			release.countDown();
			raw.shutdownNow();
			callers.shutdownNow();
		}
	}

	private record PoolBindings(@Qualifier("agentTaskExecutor") ExecutorService agent, ExecutorService background) {
	}

	private Fixture fixture(String run, boolean enabled, boolean langfuse) {
		return fixture(run, enabled, langfuse, false);
	}

	private Fixture fixture(String run, boolean enabled, boolean langfuse, boolean model) {
		var property = new DataAgentProperties();
		property.getModelObservability().setEnabled(enabled);
		property.getModelObservability().setUsageMode(model ? UsageMode.MODEL : UsageMode.LEGACY);
		var telemetry = new OpenTelemetryConfig();
		telemetry.setEnabled(langfuse);
		telemetry.setHost("https://otel.invalid");
		telemetry.setPublicKey("fixture");
		telemetry.setSecretKey("fixture");
		var tracer = provider.get("b2-test");
		var langfuseService = new LangfuseService(tracer, telemetry, property);
		var root = langfuseService.startLLMSpan("graph-run", GraphRequest.builder().threadId(run).build());
		roots.add(root);
		runs.add(run);
		return new Fixture(new NodeTracingLifecycleListener(tracer, langfuseService, property, telemetry),
				RunnableConfig.builder().threadId(run).build(), root);
	}

	private void execute(Fixture fixture, String name, Supplier<Map<String, Object>> body) {
		var output = invoke(fixture, name, body);
		fixture.listener().after(name, output, fixture.config(), 0L);
	}

	private Flux<?> publisher(Fixture fixture, String name, Supplier<Map<String, Object>> body) {
		return (Flux<?>) invoke(fixture, name, body).get("flux");
	}

	private Map<String, Object> invoke(Fixture fixture, String name, Supplier<Map<String, Object>> body) {
		fixture.listener().before(name, Map.of(), fixture.config(), 0L);
		return fixture.listener()
			.traceAction(name, state -> body.get())
			.apply(new OverAllState(), fixture.config())
			.join();
	}

	private void expectChat(List<Execution> capture, RuntimeException ex) {
		server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(request -> {
			capture.add(new Execution(Thread.currentThread(), Span.current().getSpanContext()));
			if (ex != null) {
				throw ex;
			}
			return withSuccess(CHAT_RESPONSE, MediaType.APPLICATION_JSON).createResponse(request);
		});
	}

	private UsageObservedOpenAiApi api(ExchangeFunction exchange) {
		return api(exchange, false);
	}

	private UsageObservedOpenAiApi api(ExchangeFunction exchange, boolean model) {
		return new UsageObservedOpenAiApi(BASE_URL, new SimpleApiKey("fake"), new HttpHeaders(), CHAT_PATH,
				EMBEDDING_PATH, rest, WebClient.builder().exchangeFunction(exchange),
				RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER, provider.get("b2-model"), StreamUsageContract.OPENAI,
				model ? ObservationMode.NATIVE : ObservationMode.SHADOW);
	}

	private StreamLlmService llm(UsageObservedOpenAiApi api) {
		var registry = mock(AiModelRegistry.class);
		when(registry.getChatClient()).thenReturn(ChatClient.create(OpenAiChatModel.builder().openAiApi(api).build()));
		return new StreamLlmService(registry);
	}

	private static ChatCompletionRequest request(String model, boolean stream) {
		return new ChatCompletionRequest(List.of(new ChatCompletionMessage("hello", Role.USER)), model, 0.0, stream);
	}

	private static ClientResponse sse(String data) {
		return ClientResponse.create(HttpStatus.OK)
			.header(HttpHeaders.CONTENT_TYPE, "text/event-stream")
			.body(data)
			.build();
	}

	private List<SpanData> spans(String name) {
		return exporter.getFinishedSpans().stream().filter(s -> name.equals(s.getName())).toList();
	}

	private SpanData only(String name) {
		var spans = spans(name);
		assertEquals(1, spans.size(), name);
		return spans.get(0);
	}

	private static void assertParent(SpanData child, SpanContext parent) {
		assertEquals(parent.getTraceId(), child.getTraceId());
		assertEquals(parent.getSpanId(), child.getParentSpanId());
	}

	private static String attr(SpanData span, String name) {
		return span.getAttributes().get(AttributeKey.stringKey("langfuse.observation." + name));
	}

	private record Fixture(NodeTracingLifecycleListener listener, RunnableConfig config, Span root) {
	}

	private record Execution(Thread thread, SpanContext parent) {
	}

	public record Structured(String answer) {
	}

	interface FirstNode extends NodeAction {

	}

	interface SecondNode extends NodeAction {

	}

	@Test
	void schemaTraceSharesModelSpanAndRecordsTypedInput(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
			throws java.io.IOException {
		var journal = InteractionSessionTest.journal(dir);
		var segment = journal.start("interaction", false, "test", null, "synthetic");
		var visit = segment.enter("recall", "recall", Map.of());
		var fixture = fixture("tools", true, true);
		server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(withSuccess("""
				{"id":"t","model":"model","choices":[{"index":0,"finish_reason":"tool_calls","message":{
				"role":"assistant","tool_calls":[{"id":"r","type":"function","function":{
				"name":"retrieve_schema","arguments":"{\\"query\\":\\"orders\\"}"}}]}}]}
				""", MediaType.APPLICATION_JSON));
		server.expect(requestTo(BASE_URL + EMBEDDING_PATH)).andRespond(withSuccess("""
				{"model":"model","data":[{"embedding":[0.5],"index":0}]}
				""", MediaType.APPLICATION_JSON));
		server.expect(requestTo(BASE_URL + CHAT_PATH)).andRespond(withSuccess("""
				{"id":"t2","model":"model","choices":[{"index":0,"finish_reason":"stop",
				"message":{"role":"assistant","content":"{\\"tables\\":[\\"orders\\"]}"}}]}
				""", MediaType.APPLICATION_JSON));
		var api = api(req -> Mono.error(new AssertionError("Unexpected stream")));
		var registry = mock(AiModelRegistry.class);
		when(registry.getChatClient()).thenReturn(ChatClient.create(InteractionSession.chat(journal, "deepseek",
				OpenAiChatModel.builder().openAiApi(api).toolCallingManager(JournalTools.manager()).build())));
		var store = mock(VectorStore.class);
		when(store.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
			api.embeddings(new EmbeddingRequest<>(List.of("orders"), "model"));
			return List.of();
		});
		var metadata = mock(MetadataDocumentRetriever.class);
		when(metadata.find(org.mockito.ArgumentMatchers.eq(store), any(), org.mockito.ArgumentMatchers.anyInt()))
			.thenReturn(List.of(new Document("orders", Map.of("name", "orders"))));
		var props = new DataAgentProperties();
		props.getModelObservability().setEnabled(true);
		props.getModelObservability().setSchemaToolsEnabled(true);
		var vectors = new AgentVectorStoreServiceImpl(store, Optional.empty(), props, mock(DynamicFilterService.class),
				metadata);
		var agent = new SchemaCompletionAgent(registry, mock(SchemaService.class), vectors, mock(DatabaseUtil.class),
				props);
		var request = SchemaLinkRequest.builder().agentId("1").datasourceId(1).canonicalQuery("orders").build();
		execute(fixture, "completion", () -> {
			try (var scope = visit.context(io.opentelemetry.context.Context.current()).makeCurrent()) {
				assertEquals(List.of("orders"), agent.complete(request, List.of(), List.of()));
				return Map.of("tables", "orders");
			}
		});
		server.verify();
		var calls = exporter.getFinishedSpans().stream().filter(s -> s.getName().startsWith("model.")).toList();
		assertEquals(List.of("agent_runtime", "embedding_runtime", "agent_runtime"),
				calls.stream().map(s -> attr(s, "metadata.call_source")).toList());
		calls.forEach(span -> assertParent(span, only("completion").getSpanContext()));
		visit.end(com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status.COMPLETED, null, "ok");
		segment.finish(com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status.COMPLETED, null, null);
		var history = journal.store().read(journal.store().runs().get(0));
		assertEquals(List.of(), history.issues());
		var modelEvents = history.events().stream().filter(e -> "MODEL_ATTEMPT_COMPLETED".equals(e.type())).toList();
		assertEquals(calls.stream().map(SpanData::getSpanId).toList(),
				modelEvents.stream().map(e -> e.interaction().spanId()).toList());
		var typed = history.events()
			.stream()
			.filter(e -> "TOOL_BUSINESS_ENTERED".equals(e.type()))
			.findFirst()
			.orElseThrow();
		assertEquals("\"orders\"", new String(journal.store().load(typed.runId(), typed.input()),
				java.nio.charset.StandardCharsets.UTF_8));
		assertEquals(1, history.events().stream().filter(e -> "TOOL_EXECUTION_COMPLETED".equals(e.type())).count());
		assertEquals("accepted", attr(only("schema.tool"), "metadata.result_delivery"));
	}

}
