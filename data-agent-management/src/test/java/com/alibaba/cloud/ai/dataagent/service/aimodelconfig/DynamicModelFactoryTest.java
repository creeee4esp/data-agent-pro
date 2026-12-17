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

import com.alibaba.cloud.ai.dataagent.common.TestFixtures;
import com.alibaba.cloud.ai.dataagent.config.DataAgentConfiguration;
import com.alibaba.cloud.ai.dataagent.entity.ChatContextSummary;
import com.alibaba.cloud.ai.dataagent.entity.ChatSession;
import com.alibaba.cloud.ai.dataagent.mapper.ChatContextSummaryMapper;
import com.alibaba.cloud.ai.dataagent.service.chat.ChatSessionService;
import com.alibaba.cloud.ai.dataagent.service.chat.SessionEventPublisher;
import com.alibaba.cloud.ai.dataagent.service.chat.SessionTitleService;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.ContextSummaryService;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.MultiTurnContextManager;
import com.alibaba.cloud.ai.dataagent.service.langfuse.ModelCallSource;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.llm.impls.StreamLlmService;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreServiceImpl;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.DynamicFilterService;
import com.alibaba.cloud.ai.dataagent.service.vector.MetadataDocumentRetriever;
import com.alibaba.cloud.ai.dataagent.splitter.SemanticTextSplitter;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.connector.accessor.Accessor;
import com.alibaba.cloud.ai.dataagent.connector.accessor.AccessorFactory;
import com.alibaba.cloud.ai.dataagent.dto.datasource.SchemaInitRequest;
import com.alibaba.cloud.ai.dataagent.entity.AgentKnowledge;
import com.alibaba.cloud.ai.dataagent.entity.BusinessKnowledge;
import com.alibaba.cloud.ai.dataagent.enums.EmbeddingStatus;
import com.alibaba.cloud.ai.dataagent.enums.KnowledgeType;
import com.alibaba.cloud.ai.dataagent.mapper.BusinessKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.mapper.AgentKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.service.agent.AgentStartupInitialization;
import com.alibaba.cloud.ai.dataagent.service.business.BusinessKnowledgeServiceImpl;
import com.alibaba.cloud.ai.dataagent.service.knowledge.AgentKnowledgeResourceManager;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaServiceImpl;
import com.alibaba.cloud.ai.dataagent.service.schema.TableMetadataService;
import io.opentelemetry.context.Context;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ArrayBlockingQueue;
import com.alibaba.cloud.ai.dataagent.config.OpenTelemetryConfig;
import com.alibaba.cloud.ai.dataagent.dto.GraphRequest;
import com.alibaba.cloud.ai.dataagent.dto.ModelConfigDTO;
import com.alibaba.cloud.ai.dataagent.entity.ModelConfig;
import com.alibaba.cloud.ai.dataagent.enums.ModelType;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties.UsageMode;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.UsageObservedOpenAiApi.StreamUsageContract;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.UsageObservedOpenAiApiTest.RecordingExporter;
import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.workflow.node.IntentRecognitionNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.transport.ProxyProvider;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.TRACE_THREAD_ID;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.TRACE_USAGE_VERSION;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DynamicModelFactoryTest {

	private final RecordingExporter exporter = new RecordingExporter();

	private final SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
		.addSpanProcessor(SimpleSpanProcessor.create(this.exporter))
		.build();

	private DynamicModelFactory dynamicModelFactory;

	private HttpServer providerServer;

	private HttpServer proxyServer;

	private List<CapturedRequest> providerRequests;

	private List<CapturedRequest> proxyRequests;

	private String providerBaseUrl;

	@BeforeEach
	void setUp() throws IOException {
		dynamicModelFactory = new DynamicModelFactory();
		providerRequests = new CopyOnWriteArrayList<>();
		providerServer = startServer(providerRequests, false);
		providerBaseUrl = "http://127.0.0.1:" + providerServer.getAddress().getPort();
	}

	@AfterEach
	void tearDown() {
		tracerProvider.close();
		providerServer.stop(0);
		if (proxyServer != null) {
			proxyServer.stop(0);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void createChatModel_validConfig_returnsChatModel(boolean shadow) {
		dynamicModelFactory = factory(shadow, true);
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test-key")
			.baseUrl(providerBaseUrl)
			.modelName("gpt-4")
			.temperature(0.7)
			.maxTokens(2000)
			.build();

		ChatModel chatModel = dynamicModelFactory.createChatModel(config);
		assertEquals("provider response", chatModel.call("Hello"));
		CapturedRequest request = singleProviderRequest();
		assertEquals("/v1/chat/completions", request.path());
		assertEquals("Bearer sk-test-key", request.authorization());
		assertTrue(request.body().contains("\"model\":\"gpt-4\""));
		assertTrue(request.body().contains("\"temperature\":0.7"));
		assertTrue(request.body().contains("\"max_tokens\":2000"));
		assertTrue(request.body().contains("Hello"));
	}

	@Test
	void createChatModel_emptyBaseUrl_throwsException() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test")
			.baseUrl("")
			.modelName("gpt-4")
			.build();

		assertThrows(IllegalArgumentException.class, () -> dynamicModelFactory.createChatModel(config));
	}

	@Test
	void createChatModel_nullBaseUrl_throwsException() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test")
			.baseUrl(null)
			.modelName("gpt-4")
			.build();

		assertThrows(IllegalArgumentException.class, () -> dynamicModelFactory.createChatModel(config));
	}

	@Test
	void createChatModel_emptyModelName_throwsException() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test")
			.baseUrl("http://localhost:8080")
			.modelName("")
			.build();

		assertThrows(IllegalArgumentException.class, () -> dynamicModelFactory.createChatModel(config));
	}

	@Test
	void createChatModel_nonCustomProviderWithoutApiKey_throwsException() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("")
			.baseUrl("http://localhost:8080")
			.modelName("gpt-4")
			.build();

		assertThrows(IllegalArgumentException.class, () -> dynamicModelFactory.createChatModel(config));
	}

	@Test
	void createChatModel_customProviderWithoutApiKey_succeeds() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("custom")
			.apiKey("")
			.baseUrl(providerBaseUrl)
			.modelName("local-model")
			.build();

		ChatModel chatModel = dynamicModelFactory.createChatModel(config);
		assertEquals("provider response", chatModel.call("Hello"));
		assertEquals("/v1/chat/completions", singleProviderRequest().path());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void createChatModel_withCompletionsPath_succeeds(boolean shadow) {
		dynamicModelFactory = factory(shadow, true);
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("custom")
			.apiKey("")
			.baseUrl(providerBaseUrl)
			.modelName("local-model")
			.completionsPath("/custom/chat")
			.build();

		ChatModel chatModel = dynamicModelFactory.createChatModel(config);
		assertEquals("provider response", chatModel.call("Hello"));
		assertEquals("/custom/chat", singleProviderRequest().path());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void createEmbeddingModel_validConfig_returnsEmbeddingModel(boolean shadow) {
		dynamicModelFactory = factory(shadow, true);
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test-key")
			.baseUrl(providerBaseUrl)
			.modelName("text-embedding-ada-002")
			.build();

		EmbeddingModel embeddingModel = dynamicModelFactory.createEmbeddingModel(config);
		assertSame(RetryUtils.DEFAULT_RETRY_TEMPLATE, ReflectionTestUtils.getField(embeddingModel, "retryTemplate"));
		assertEquals(MetadataMode.EMBED, ReflectionTestUtils.getField(embeddingModel, "metadataMode"));
		assertArrayEquals(new float[] { 0.125f, 0.875f }, embeddingModel.embed("Hello"));
		CapturedRequest request = singleProviderRequest();
		assertEquals("/v1/embeddings", request.path());
		assertEquals("Bearer sk-test-key", request.authorization());
		assertTrue(request.body().contains("\"model\":\"text-embedding-ada-002\""));
		assertTrue(request.body().contains("Hello"));
	}

	@Test
	void createEmbeddingModel_emptyBaseUrl_throwsException() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test")
			.baseUrl("")
			.modelName("text-embedding-ada-002")
			.build();

		assertThrows(IllegalArgumentException.class, () -> dynamicModelFactory.createEmbeddingModel(config));
	}

	@Test
	void createEmbeddingModel_customProviderWithoutApiKey_succeeds() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("custom")
			.apiKey("")
			.baseUrl(providerBaseUrl)
			.modelName("local-embed")
			.build();

		EmbeddingModel embeddingModel = dynamicModelFactory.createEmbeddingModel(config);
		assertArrayEquals(new float[] { 0.125f, 0.875f }, embeddingModel.embed("Hello"));
		assertEquals("/v1/embeddings", singleProviderRequest().path());
	}

	@Test
	void createEmbeddingModel_withEmbeddingsPath_succeeds() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("custom")
			.apiKey("")
			.baseUrl(providerBaseUrl)
			.modelName("local-embed")
			.embeddingsPath("/custom/embeddings")
			.build();

		EmbeddingModel embeddingModel = dynamicModelFactory.createEmbeddingModel(config);
		assertArrayEquals(new float[] { 0.125f, 0.875f }, embeddingModel.embed("Hello"));
		assertEquals("/custom/embeddings", singleProviderRequest().path());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void createEmbeddingModel_withBasePathAndEmbeddingsPath_preservesBothPaths(boolean shadow) {
		dynamicModelFactory = factory(shadow, true);
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("custom")
			.apiKey("")
			.baseUrl(providerBaseUrl + "/compatible-mode/v1")
			.modelName("local-embed")
			.embeddingsPath("/embeddings")
			.build();

		EmbeddingModel embeddingModel = dynamicModelFactory.createEmbeddingModel(config);
		assertArrayEquals(new float[] { 0.125f, 0.875f }, embeddingModel.embed("Hello"));
		assertEquals("/compatible-mode/v1/embeddings", singleProviderRequest().path());
	}

	@Test
	void createChatModel_withProxy_routesRequestThroughProxy() throws IOException {
		proxyRequests = new CopyOnWriteArrayList<>();
		proxyServer = startServer(proxyRequests, false);
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test-key")
			.baseUrl("http://provider.invalid")
			.modelName("gpt-4")
			.proxyEnabled(true)
			.proxyHost("127.0.0.1")
			.proxyPort(proxyServer.getAddress().getPort())
			.build();

		ChatModel chatModel = dynamicModelFactory.createChatModel(config);
		assertEquals("provider response", chatModel.call("Hello through proxy"));
		assertTrue(providerRequests.isEmpty());
		assertEquals(1, proxyRequests.size());
		assertTrue(proxyRequests.get(0).path().contains("/v1/chat/completions"));
		assertTrue(proxyRequests.get(0).body().contains("Hello through proxy"));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void createChatModel_withProxyAndAuth_answersProxyChallenge(boolean shadow) throws IOException {
		dynamicModelFactory = factory(shadow, true);
		proxyRequests = new CopyOnWriteArrayList<>();
		proxyServer = startServer(proxyRequests, true);
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test-key")
			.baseUrl("http://provider.invalid")
			.modelName("gpt-4")
			.proxyEnabled(true)
			.proxyHost("127.0.0.1")
			.proxyPort(proxyServer.getAddress().getPort())
			.proxyUsername("user")
			.proxyPassword("pass")
			.build();

		ChatModel chatModel = dynamicModelFactory.createChatModel(config);
		assertEquals("provider response", chatModel.call("Hello with proxy auth"));
		assertTrue(proxyRequests.size() >= 2);
		assertTrue(
				proxyRequests.stream().anyMatch(request -> "Basic dXNlcjpwYXNz".equals(request.proxyAuthorization())));
		assertEquals(shadow ? 1 : 0, exporter.getFinishedSpans().size());
	}

	@Test
	void createChatModel_proxyDisabled_noProxyUsed() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test-key")
			.baseUrl(providerBaseUrl)
			.modelName("gpt-4")
			.proxyEnabled(false)
			.proxyHost("127.0.0.1")
			.proxyPort(1)
			.build();

		ChatModel chatModel = dynamicModelFactory.createChatModel(config);
		assertEquals("provider response", chatModel.call("Direct"));
		assertEquals("/v1/chat/completions", singleProviderRequest().path());
	}

	@Test
	void createChatModel_proxyNull_noProxyUsed() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("openai")
			.apiKey("sk-test-key")
			.baseUrl(providerBaseUrl)
			.modelName("gpt-4")
			.proxyEnabled(null)
			.proxyHost("127.0.0.1")
			.proxyPort(1)
			.build();

		ChatModel chatModel = dynamicModelFactory.createChatModel(config);
		assertEquals("provider response", chatModel.call("Direct"));
		assertEquals("/v1/chat/completions", singleProviderRequest().path());
	}

	@Test
	void createChatModel_nullApiKey_treatedAsEmpty() {
		ModelConfigDTO config = ModelConfigDTO.builder()
			.provider("custom")
			.apiKey(null)
			.baseUrl(providerBaseUrl)
			.modelName("local-model")
			.build();

		ChatModel chatModel = dynamicModelFactory.createChatModel(config);
		assertEquals("provider response", chatModel.call("No key"));
		CapturedRequest request = singleProviderRequest();
		assertTrue(request.authorization() == null || request.authorization().isBlank()
				|| "Bearer".equals(request.authorization()));
	}

	@ParameterizedTest
	@CsvSource({ "false,true,false", "true,false,false", "true,true,true", "false,false,false" })
	void flagsSelectOriginalOrShadowApiForBothModels(boolean enabled, boolean langfuse, boolean shadow) {
		// 双开关共同控制采集，只有实际请求才产生一个 Span。
		var factory = factory(enabled, langfuse);
		var config = localConfig("test-model").build();
		var chat = factory.createChatModel(config);
		var embedding = factory.createEmbeddingModel(config);
		var expectedApi = shadow ? UsageObservedOpenAiApi.class : OpenAiApi.class;
		assertEquals(expectedApi, ReflectionTestUtils.getField(chat, "openAiApi").getClass());
		assertEquals(expectedApi, ReflectionTestUtils.getField(embedding, "openAiApi").getClass());
		assertTrue(exporter.getFinishedSpans().isEmpty());
		assertEquals("provider response", chat.call("Hello"));
		assertArrayEquals(new float[] { 0.125f, 0.875f }, embedding.embed("Hello"));
		assertEquals(2, providerRequests.size());
		var spans = exporter.getFinishedSpans();
		assertEquals(shadow ? 2 : 0, spans.size());
		if (shadow) {
			assertShadow(spans.get(0), "model.chat", "test-model", "chat", "success", "provider_reported");
			assertEquals("1", attr(spans.get(0), "metadata.input_tokens"));
			assertEquals("2", attr(spans.get(0), "metadata.output_tokens"));
			assertEquals("3", attr(spans.get(0), "metadata.total_tokens"));
			assertShadow(spans.get(1), "model.embedding", "test-embedding-model", "embedding", "success",
					"provider_reported");
			assertEquals("1", attr(spans.get(1), "metadata.input_tokens"));
			assertNull(attr(spans.get(1), "metadata.output_tokens"));
			assertEquals("1", attr(spans.get(1), "metadata.total_tokens"));
		}
	}

	@ParameterizedTest
	@CsvSource({ "openai,https://api.openai.com,,OPENAI", "openai,https://api.openai.com/v1/,/chat/completions,OPENAI",
			"deepseek,https://api.deepseek.com,,DEEPSEEK",
			"deepseek,https://api.deepseek.com,/chat/completions,DEEPSEEK",
			"openai,https://gateway.example.invalid,,UNVERIFIED",
			"deepseek,https://api.deepseek.com.gateway.example.invalid,,UNVERIFIED",
			"openai,https://api.openai.com,/other/chat,UNVERIFIED", "deepseek,https://api.openai.com,,UNVERIFIED",
			"custom,https://api.openai.com,,UNVERIFIED" })
	void protocolRequiresMatchingProviderAndVerifiedEndpoint(String provider, String url, String path,
			StreamUsageContract expected) {
		var config = localConfig("any-model").provider(provider).baseUrl(url).completionsPath(path).build();
		var chat = factory(true, true).createChatModel(config);
		var api = ReflectionTestUtils.getField(chat, "openAiApi");
		assertEquals(expected, ReflectionTestUtils.getField(api, "streamUsageContract"));
		assertTrue(exporter.getFinishedSpans().isEmpty());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void streamingKeepsPathOptionsAndTransport(boolean shadow) {
		var config = localConfig("stream-model").completionsPath("/stream/chat").build();
		var model = factory(shadow, true).createChatModel(config);
		var text = model.stream(new Prompt("Hello"))
			.flatMapIterable(response -> response.getResults())
			.mapNotNull(generation -> generation.getOutput().getText())
			.collectList()
			.block(Duration.ofSeconds(10));

		assertEquals("stream response", String.join("", text));
		var request = singleProviderRequest();
		assertEquals("/stream/chat", request.path());
		assertEquals("Bearer sk-test-key", request.authorization());
		assertTrue(request.body().contains("\"include_usage\":true"));
		assertTrue(request.body().contains("\"stream\":true"));
		var spans = exporter.getFinishedSpans();
		assertEquals(shadow ? 1 : 0, spans.size());
		if (shadow) {
			// 本地假网关无法证明末帧协议，即使原始流带有用量。
			assertShadow(spans.get(0), "model.chat.stream", "stream-provider-model", "chat", "success", "unavailable");
			assertNull(attr(spans.get(0), "metadata.input_tokens"));
			assertNull(attr(spans.get(0), "metadata.provider"));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void modelClientBuildersKeepJdkAndProxiedNettyTimeouts(boolean shadow) {
		var factory = factory(shadow, true);
		var direct = factory.createChatModel(localConfig("direct").build());
		var directApi = ReflectionTestUtils.getField(direct, "openAiApi");
		var directRest = ReflectionTestUtils.getField(directApi, "restClient");
		var directRequests = ReflectionTestUtils.getField(directRest, "clientRequestFactory");
		assertInstanceOf(JdkClientHttpRequestFactory.class, directRequests);
		assertEquals(Duration.ofMinutes(3), ReflectionTestUtils.getField(directRequests, "readTimeout"));

		var proxy = factory
			.createChatModel(localConfig("proxy").proxyEnabled(true).proxyHost("127.0.0.1").proxyPort(8181).build());
		var proxyApi = ReflectionTestUtils.getField(proxy, "openAiApi");
		var proxyRest = ReflectionTestUtils.getField(proxyApi, "restClient");
		assertInstanceOf(HttpComponentsClientHttpRequestFactory.class,
				ReflectionTestUtils.getField(proxyRest, "clientRequestFactory"));
		var web = ReflectionTestUtils.getField(proxyApi, "webClient");
		var exchange = ReflectionTestUtils.getField(web, "exchangeFunction");
		var connector = ReflectionTestUtils.getField(exchange, "connector");
		var client = assertInstanceOf(HttpClient.class, ReflectionTestUtils.getField(connector, "httpClient"));
		var configuration = client.configuration();
		assertEquals(Duration.ofMinutes(3), configuration.responseTimeout());
		var proxyProvider = configuration.proxyProviderSupplier().get();
		assertEquals(ProxyProvider.Proxy.HTTP, proxyProvider.getType());
		assertEquals(new InetSocketAddress("127.0.0.1", 8181), proxyProvider.getAddress().get());
	}

	@Test
	void shadowRecordsHttpErrorWithoutUsageOrChangingException() {
		var model = factory(true, true).createChatModel(localConfig("failed-model").completionsPath("/bad").build());
		var exception = assertThrows(NonTransientAiException.class, () -> model.call("Hello"));
		assertTrue(exception.getMessage().contains("fixture rejected"));
		assertEquals(1, providerRequests.size());
		var spans = exporter.getFinishedSpans();
		assertEquals(1, spans.size());
		var span = spans.get(0);
		assertShadow(span, "model.chat", "failed-model", "chat", "error", "unavailable");
		assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
		assertNull(attr(span, "metadata.input_tokens"));
	}

	@ParameterizedTest
	@CsvSource({ "false,false,1", "true,false,1", "false,true,2", "true,true,2" })
	void shadowDoesNotChangeExistingRootAndNodeUsage(boolean shadow, boolean stream, long legacyCopies) {
		var telemetry = new OpenTelemetryConfig();
		telemetry.setEnabled(true);
		var legacy = new LangfuseService(tracerProvider.get("legacy-test"), telemetry);
		String runId = "b1-legacy-" + shadow + "-" + stream;
		var root = legacy.startLLMSpan("legacy", GraphRequest.builder().threadId(runId).build());
		LangfuseService.registerActiveAccumulator(runId);
		try {
			var model = factory(shadow, true)
				.createChatModel(localConfig("stream-model").completionsPath("/stream/chat").build());
			var state = TestFixtures.createStateWith(Map.of(TRACE_THREAD_ID, runId));
			var prompt = new Prompt("Hello");
			var responses = stream ? model.stream(prompt) : Mono.fromSupplier(() -> model.call(prompt)).flux();
			FluxUtil
				.createStreamingGeneratorWithMessages(IntentRecognitionNode.class, state,
						text -> Map.of("result", text), responses)
				.blockLast(Duration.ofSeconds(10));
			// Spring AI 的流式末帧用量会在旧累加器中重复出现，保持 B1 开关前后一致。
			assertArrayEquals(new long[] { legacyCopies, 2 * legacyCopies },
					LangfuseService.takeActiveAccumulator(runId));
			legacy.endSpanSuccess(root, runId, "stream response");
			var spans = exporter.getFinishedSpans();
			assertEquals(shadow ? 2 : 1, spans.size());
			var rootData = spans.stream().filter(span -> "legacy".equals(span.getName())).findFirst().orElseThrow();
			assertEquals(legacyCopies,
					rootData.getAttributes().get(AttributeKey.longKey("gen_ai.usage.prompt_tokens")));
			assertEquals(2 * legacyCopies,
					rootData.getAttributes().get(AttributeKey.longKey("gen_ai.usage.completion_tokens")));
			assertEquals(3 * legacyCopies,
					rootData.getAttributes().get(AttributeKey.longKey("gen_ai.usage.total_tokens")));
			if (shadow && !stream) {
				assertEquals("3", attr(spans.get(0), "metadata.total_tokens"));
				assertNull(attr(spans.get(0), "usage_details"));
			}
			assertEquals(1, providerRequests.size());
		}
		finally {
			LangfuseService.discardAccumulators(runId);
			root.end();
		}
	}

	@Test
	void registryCachesRealObservedModelsAndBuildsNewModelsAfterRefresh() {
		var configs = mock(ModelConfigDataService.class);
		when(configs.getActiveConfigByType(ModelType.CHAT)).thenReturn(localConfig("first-chat").build(),
				localConfig("new-chat").completionsPath("/next/chat").build());
		when(configs.getActiveConfigByType(ModelType.EMBEDDING)).thenReturn(localConfig("first-embedding").build(),
				localConfig("new-embedding").embeddingsPath("/next/embeddings").build());
		var factory = spy(factory(true, true));
		var registry = new AiModelRegistry(factory, configs);
		var chat = registry.getChatClient();
		var embedding = registry.getEmbeddingModel();
		assertSame(chat, registry.getChatClient());
		assertSame(embedding, registry.getEmbeddingModel());
		assertEquals(0, providerRequests.size());
		assertEquals(0, exporter.getFinishedSpans().size());

		registry.refreshChat();
		registry.refreshEmbedding();
		var nextChat = registry.getChatClient();
		var nextEmbedding = registry.getEmbeddingModel();
		assertNotSame(chat, nextChat);
		assertNotSame(embedding, nextEmbedding);
		assertEquals("provider response", nextChat.prompt().user("Hi").call().content());
		assertArrayEquals(new float[] { 0.125f, 0.875f }, nextEmbedding.embed("Hi"));
		verify(factory, times(2)).createChatModel(any());
		verify(factory, times(2)).createEmbeddingModel(any());
		assertEquals(List.of("/next/chat", "/next/embeddings"),
				providerRequests.stream().map(CapturedRequest::path).toList());
		assertTrue(providerRequests.get(0).body().contains("\"model\":\"new-chat\""));
		assertTrue(providerRequests.get(1).body().contains("\"model\":\"new-embedding\""));
		assertEquals(2, exporter.getFinishedSpans().size());
	}

	@Test
	void managementProbesUseTemporaryObservedModelsAndStillValidateEmbeddingDimension() {
		var configs = mock(ModelConfigDataService.class);
		var chat = connectionConfig(1, ModelType.CHAT);
		var embedding = connectionConfig(2, ModelType.EMBEDDING);
		when(configs.findById(1)).thenReturn(chat);
		when(configs.findById(2)).thenReturn(embedding);
		var registry = mock(AiModelRegistry.class);
		var props = new DataAgentProperties();
		props.getVectorStore().setEmbeddingDimension(2);
		var service = new ModelConfigOpsService(configs, factory(true, true), registry,
				new EmbeddingModelCompatibilityValidator(props));
		service.testConnection(1);
		service.testConnection(2);
		props.getVectorStore().setEmbeddingDimension(3);
		assertThatThrownBy(() -> service.testConnection(2))
			.hasMessageContaining("Embedding dimension 2 does not match vector-store dimension 3");
		verifyNoInteractions(registry);
		assertEquals(List.of("/v1/chat/completions", "/v1/embeddings", "/v1/embeddings"),
				providerRequests.stream().map(CapturedRequest::path).toList());
		assertEquals(3, exporter.getFinishedSpans().size());
		exporter.getFinishedSpans().forEach(span -> {
			assertEquals("admin_connectivity_test", attr(span, "metadata.call_source"));
			assertFalse(span.getParentSpanContext().isValid());
		});
	}

	@ParameterizedTest
	@CsvSource({ "false,LEGACY", "true,LEGACY", "false,MODEL", "true,MODEL" })
	void sameChatModelSeparatesAgentSummaryTitleAndAdmin(boolean callerRuns, UsageMode mode) throws Exception {
		// 单线程先阻塞，分别验证节点结束后执行和队列已满时原线程执行。
		var raw = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(4),
				new ThreadPoolExecutor.CallerRunsPolicy());
		var release = new CountDownLatch(1);
		try {
			var blocker = raw.submit(() -> release.await(15, TimeUnit.SECONDS));
			if (callerRuns) {
				for (int i = 0; i < 4; i++) {
					raw.submit(() -> 1);
				}
			}
			var pool = Context.root().wrap(raw);
			var properties = observedProperties(mode);
			var factory = new DynamicModelFactory(properties, testTelemetry(), tracerProvider.get("background"));
			var registry = mock(AiModelRegistry.class);
			var model = factory.createChatModel(localConfig("shared-chat").build());
			when(registry.getChatClient()).thenReturn(ChatClient.create(model));
			var llm = new StreamLlmService(registry);
			properties.getContextSummary().setMaxRawTurns(0);
			properties.getContextSummary().setKeepRecentTurns(0);
			var summaries = mock(ChatContextSummaryMapper.class);
			var row = new ChatContextSummary();
			row.setCoveredTurns(0);
			row.setVersion(0);
			when(summaries.selectByConversationId("conv")).thenReturn(row);
			when(summaries.claimLease(eq("conv"), anyString(), any(), any())).thenReturn(1);
			when(summaries.updateSummary(eq("conv"), eq("stream response"), eq(1), eq(0), anyString(), any()))
				.thenReturn(1);
			var memory = new InMemoryChatMemoryRepository();
			var summary = new ContextSummaryService(summaries, memory, llm, pool, properties);
			var turns = new MultiTurnContextManager(properties, summary, memory);
			var sessions = mock(ChatSessionService.class);
			when(sessions.findBySessionId(anyString())).thenAnswer(inv -> new ChatSession(inv.getArgument(0), 1,
					"新会话", "active", 1L));
			var titles = new SessionTitleService(sessions, mock(SessionEventPublisher.class), llm, pool);
			var admin = admin(factory, ModelType.CHAT, "shared-chat");
			runNode(properties, () -> {
				assertEquals("provider response", model.call("online"));
				admin.testConnection(1);
				assertEquals(ModelCallSource.AGENT_RUNTIME, ModelCallSource.from(Context.current()));
				turns.beginTurn("conv", "question");
				turns.appendPlannerChunk("conv", "plan");
				turns.finishTurn("conv");
				titles.scheduleTitleGeneration("a", "one");
				titles.scheduleTitleGeneration("b", "two");
				assertEquals(ModelCallSource.AGENT_RUNTIME, ModelCallSource.from(Context.current()));
				assertEquals("provider response", model.call("restored"));
			});
			assertEquals(callerRuns ? 6 : 3, providerRequests.size());
			release.countDown();
			assertTrue(blocker.get(5, TimeUnit.SECONDS));
			raw.shutdown();
			assertTrue(raw.awaitTermination(15, TimeUnit.SECONDS));
			verify(summaries).updateSummary(eq("conv"), eq("stream response"), eq(1), eq(0), anyString(), any());
			verify(sessions).renameSession("a", "stream response");
			verify(sessions).renameSession("b", "stream response");
			assertEquals(6, providerRequests.size());
			assertTrue(providerRequests.stream().allMatch(r -> r.body().contains("shared-chat")));
			var calls = modelSpans();
			assertEquals(6, calls.size());
			assertEquals(List.of("admin_connectivity_test", "agent_runtime", "agent_runtime", "background_summary",
					"session_title", "session_title"), calls.stream().map(s -> attr(s, "metadata.call_source")).sorted().toList());
			for (var call : calls) {
				assertEquals("shared-chat", attr(call, mode == UsageMode.MODEL ? "model.name" : "metadata.model_name"));
				assertEquals(mode.version, attr(call, "metadata.usage_version"));
				if (List.of("background_summary", "session_title").contains(attr(call, "metadata.call_source"))) {
					assertEquals(calls.stream().filter(s -> "agent_runtime".equals(attr(s, "metadata.call_source")))
						.findFirst().orElseThrow().getTraceId(), attr(call, "metadata.trigger_trace_id"));
				}
				assertNodeOrDetached(call, "agent_runtime");
			}
			if (mode == UsageMode.MODEL) {
				var node = exporter.getFinishedSpans().stream().filter(s -> "source-node".equals(s.getName()))
					.findFirst().orElseThrow();
				assertEquals(2L, count(node, "model_requests"));
				assertEquals(6L, count(node, "known_total_tokens"));
			}
		}
		finally {
			release.countDown();
			raw.shutdownNow();
		}
	}

	@Test
	void parallelTitleTasksStartIndependentTracesForBothSessions() throws Exception {
		var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
		try {
			var registry = mock(AiModelRegistry.class);
			var model = factory(true, true).createChatModel(localConfig("shared-chat").build());
			when(registry.getChatClient()).thenReturn(ChatClient.create(model));
			var sessions = mock(ChatSessionService.class);
			var entered = new CountDownLatch(2);
			when(sessions.findBySessionId(anyString())).thenAnswer(inv -> {
				entered.countDown();
				assertTrue(entered.await(5, TimeUnit.SECONDS));
				return new ChatSession(inv.getArgument(0), 1, "新会话", "active", 1L);
			});
			var titles = new SessionTitleService(sessions, mock(SessionEventPublisher.class),
					new StreamLlmService(registry), Context.root().wrap(pool));
			runNode(() -> {
				titles.scheduleTitleGeneration("one", "first question");
				titles.scheduleTitleGeneration("two", "second question");
			});
			pool.shutdown();
			assertTrue(pool.awaitTermination(15, TimeUnit.SECONDS));
			verify(sessions).renameSession("one", "stream response");
			verify(sessions).renameSession("two", "stream response");
			assertEquals(2, providerRequests.size());
			var calls = modelSpans();
			assertEquals(2, calls.size());
			assertNotEquals(calls.get(0).getTraceId(), calls.get(1).getTraceId());
			for (var call : calls) {
				assertEquals("session_title", attr(call, "metadata.call_source"));
				assertNodeOrDetached(call, "agent_runtime");
			}
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void sameEmbeddingModelDistinguishesOnlineWriteAndAdminThenRestoresNode() {
		var factory = factory(true, true);
		var model = factory.createEmbeddingModel(localConfig("shared-embedding").build());
		var vectors = vectors(model);
		var admin = admin(factory, ModelType.EMBEDDING, "shared-embedding");
		var filter = new FilterExpressionBuilder().eq("agentId", "1").build();
		runNode(() -> {
			vectors.similaritySearch("query", filter, 1, 0);
			assertEquals(ModelCallSource.AGENT_RUNTIME, ModelCallSource.from(Context.current()));
			vectors.addDocuments("1", List.of(new Document("index", Map.of("agentId", "1"))));
			assertEquals(ModelCallSource.AGENT_RUNTIME, ModelCallSource.from(Context.current()));
			admin.testConnection(1);
			assertEquals(ModelCallSource.AGENT_RUNTIME, ModelCallSource.from(Context.current()));
		});
		assertEquals(3, providerRequests.size());
		assertTrue(providerRequests.stream().allMatch(r -> r.body().contains("shared-embedding")));
		var calls = modelSpans();
		assertEquals(List.of("embedding_runtime", "offline_indexing", "admin_connectivity_test"),
				calls.stream().map(s -> attr(s, "metadata.call_source")).toList());
		for (var call : calls) {
			assertEquals("test-embedding-model", attr(call, "metadata.model_name"));
			assertEquals("embedding", attr(call, "metadata.model_type"));
			assertNodeOrDetached(call, "embedding_runtime");
		}
	}

	@Test
	void dimensionProbeInheritsIndexingAndCacheHitDoesNotCreateRequests() {
		var properties = new DataAgentProperties();
		properties.getVectorStore().setEmbeddingDimension(2);
		var factory = factory(true, true);
		var model = factory.createEmbeddingModel(localConfig("dimension-probe").build());
		var registry = mock(AiModelRegistry.class);
		when(registry.getEmbeddingModel()).thenReturn(model);
		var validator = new EmbeddingModelCompatibilityValidator(properties);
		var proxy = new DataAgentConfiguration().embeddingModel(registry, validator);
		vectors(proxy).addDocuments("1", List.of(new Document("batch", Map.of("agentId", "1"))));
		assertEquals(2, providerRequests.size());
		assertTrue(providerRequests.get(0).body().contains("Hello World"));
		validator.validateModel(model);
		assertEquals(2, proxy.dimensions());
		assertEquals(2, providerRequests.size());
		validator.validateModel(factory.createEmbeddingModel(localConfig("dimension-probe").build()));
		assertEquals(3, providerRequests.size());
		assertEquals(List.of("offline_indexing", "offline_indexing", "unknown"),
				modelSpans().stream().map(s -> attr(s, "metadata.call_source")).toList());
	}

	@Test
	void schemaKnowledgeBatchAndScheduledRecoveryAreOffline() throws Exception {
		// 真实初始化、入库和补偿服务调用同一向量写入口，只有 JDBC、存储和供应商为测试替身。
		var model = factory(true, true).createEmbeddingModel(localConfig("offline").build());
		var vectors = vectors(model);
		var db = mock(Accessor.class);
		var accessors = mock(AccessorFactory.class);
		when(accessors.getAccessorByDbConfig(any())).thenReturn(db);
		when(db.fetchTables(any(), any())).thenReturn(List.of(TableInfoBO.builder().name("orders").build()));
		var executor = mock(ExecutorService.class);
		var schema = new SchemaServiceImpl(executor, accessors, mock(TableMetadataService.class), null,
				mock(DynamicFilterService.class), new DataAgentProperties(), vectors);
		var request = new SchemaInitRequest();
		request.setDbConfig(new DbConfigBO());
		request.setTables(List.of("orders"));
		assertTrue(schema.schema(1, request));
		var knowledge = new AgentKnowledge();
		knowledge.setId(7);
		knowledge.setAgentId(1);
		knowledge.setType(KnowledgeType.QA);
		knowledge.setQuestion("order count");
		new AgentKnowledgeResourceManager(null, null, vectors, null, null).doEmbedingToVectorStore(knowledge);
		var mapper = mock(BusinessKnowledgeMapper.class);
		var term = BusinessKnowledge.builder().agentId(1L).id(8L).businessTerm("orders")
			.embeddingStatus(EmbeddingStatus.PENDING).build();
		when(mapper.selectAll()).thenReturn(List.of(term));
		when(mapper.selectById(8L)).thenReturn(term);
		var configs = mock(ModelConfigDataService.class);
		when(configs.getActiveConfigByType(ModelType.EMBEDDING)).thenReturn(localConfig("offline").build());
		var business = new BusinessKnowledgeServiceImpl(mapper, vectors, null);
		var startup = new AgentStartupInitialization(null, vectors, null, business, null, mapper,
				mock(AgentKnowledgeMapper.class), configs, executor);
		startup.recoverPendingEmbeddings();
		assertEquals(EmbeddingStatus.COMPLETED, term.getEmbeddingStatus());
		assertEquals(3, providerRequests.size());
		assertEquals(3, modelSpans().size());
		modelSpans().forEach(span -> assertEquals("offline_indexing", attr(span, "metadata.call_source")));
	}

	@Test
	void splitterIncludesDimensionProbeAndEveryBatchInIndexing() {
		var model = factory(true, true).createEmbeddingModel(localConfig("split").build());
		var splitter = SemanticTextSplitter.builder().embeddingModel(model).embeddingBatchSize(1)
			.minChunkSize(10).maxChunkSize(100).similarityThreshold(0.8).build();
		runNode(() -> {
			assertFalse(splitter.splitText("第一句。第二句。").isEmpty());
			assertEquals(ModelCallSource.AGENT_RUNTIME, ModelCallSource.from(Context.current()));
		});
		assertEquals(3, providerRequests.size());
		assertEquals(3, modelSpans().size());
		for (var span : modelSpans()) {
			assertEquals("offline_indexing", attr(span, "metadata.call_source"));
			assertEquals("success", attr(span, "metadata.request_status"));
			assertFalse(span.getParentSpanContext().isValid());
		}
	}

	private AgentVectorStoreServiceImpl vectors(EmbeddingModel model) {
		var store = mock(VectorStore.class);
		when(store.similaritySearch(any(SearchRequest.class))).thenAnswer(inv -> {
			model.embed(inv.<SearchRequest>getArgument(0).getQuery());
			return List.of();
		});
		doAnswer(inv -> {
			model.embed(inv.<List<Document>>getArgument(0).get(0).getText());
			return null;
		}).when(store).add(anyList());
		return new AgentVectorStoreServiceImpl(store, Optional.empty(), new DataAgentProperties(),
				mock(DynamicFilterService.class), mock(MetadataDocumentRetriever.class));
	}

	private ModelConfigOpsService admin(DynamicModelFactory factory, ModelType type, String name) {
		var configs = mock(ModelConfigDataService.class);
		var config = connectionConfig(1, type);
		config.setModelName(name);
		when(configs.findById(1)).thenReturn(config);
		var properties = new DataAgentProperties();
		properties.getVectorStore().setEmbeddingDimension(2);
		return new ModelConfigOpsService(configs, factory, mock(AiModelRegistry.class),
				new EmbeddingModelCompatibilityValidator(properties));
	}

	private void runNode(Runnable body) {
		runNode(observedProperties(UsageMode.LEGACY), body);
	}

	private static DataAgentProperties observedProperties(UsageMode mode) {
		var properties = new DataAgentProperties();
		properties.getModelObservability().setEnabled(true);
		properties.getModelObservability().setUsageMode(mode);
		return properties;
	}

	private static OpenTelemetryConfig testTelemetry() {
		var telemetry = new OpenTelemetryConfig();
		telemetry.setEnabled(true);
		telemetry.setHost("https://otel.invalid");
		telemetry.setPublicKey("fixture");
		telemetry.setSecretKey("fixture");
		return telemetry;
	}

	private void runNode(DataAgentProperties properties, Runnable body) {
		var telemetry = testTelemetry();
		var tracer = tracerProvider.get("source-test");
		var service = new LangfuseService(tracer, telemetry, properties);
		var listener = new NodeTracingLifecycleListener(tracer, service, properties, telemetry);
		var root = service.startLLMSpan("graph", GraphRequest.builder().threadId("source-test").build());
		var config = RunnableConfig.builder().threadId("source-test").build();
		try {
			listener.before("source-node", Map.of(), config, 0L);
			var result = listener.traceAction("source-node", state -> {
				body.run();
				return Map.of("result", "ok");
			}).apply(new OverAllState(), config).join();
			listener.after("source-node", result, config, 0L);
			assertEquals(ModelCallSource.UNKNOWN, ModelCallSource.from(Context.current()));
		}
		finally {
			listener.finishThread("source-test");
			LangfuseService.discardAccumulators("source-test");
			root.end();
		}
	}

	private List<SpanData> modelSpans() {
		return exporter.getFinishedSpans().stream().filter(s -> s.getName().startsWith("model.")).toList();
	}

	private static Long count(SpanData span, String name) {
		return span.getAttributes().get(AttributeKey.longKey("langfuse.observation.metadata." + name));
	}

	@Test
	void modelRequiresBothObservationAndTransportWithCredentials() {
		var properties = observedProperties(UsageMode.MODEL);
		var config = testTelemetry();
		var tracer = tracerProvider.get("invalid");
		properties.getModelObservability().setEnabled(false);
		assertThrows(IllegalStateException.class, () -> new DynamicModelFactory(properties, config, tracer));
		properties.getModelObservability().setEnabled(true);
		config.setEnabled(false);
		assertThrows(IllegalStateException.class, () -> new LangfuseService(tracer, config, properties));
		config.setEnabled(true);
		config.setSecretKey(" ");
		assertThrows(IllegalStateException.class, () -> new DynamicModelFactory(properties, config, tracer));
		assertTrue(providerRequests.isEmpty());
	}

	@Test
	void rollbackKeepsExactlyOneAccountingSourceForEachRun() {
		var tracer = tracerProvider.get("rollback");
		var config = testTelemetry();
		var properties = observedProperties(UsageMode.LEGACY);
		for (var mode : List.of(UsageMode.LEGACY, UsageMode.MODEL, UsageMode.LEGACY)) {
			boolean nativeUsage = mode == UsageMode.MODEL;
			properties.getModelObservability().setUsageMode(mode);
			var factory = new DynamicModelFactory(properties, config, tracer);
			var service = new LangfuseService(tracer, config, properties);
			var listener = new NodeTracingLifecycleListener(tracer, service, properties, config);
			String id = "rollback-" + providerRequests.size();
			var root = service.startLLMSpan("run", GraphRequest.builder().threadId(id).build());
			var run = RunnableConfig.builder().threadId(id).build();
			try {
				listener.before("node", Map.of(), run, 0L);
				// 在途配置对象变化，甚至创建新模型时也必须使用该应用实例启动时的模式。
				properties.getModelObservability().setUsageMode(nativeUsage ? UsageMode.LEGACY : UsageMode.MODEL);
				var output = listener.traceAction("node", state -> {
					var chat = factory.createChatModel(localConfig("chat").completionsPath("/d/chat").build());
					var embedding = factory.createEmbeddingModel(localConfig("vector").embeddingsPath("/d/embeddings").build());
					for (int i = 0; i < 2; i++) {
						if (i == 1) {
							try (var ignored = ModelCallSource.vectorQuery()) {
								assertArrayEquals(new float[] { 0.125f, 0.875f }, embedding.embed("vector"));
							}
						}
						var response = chat.call(new Prompt("hello"));
						FluxUtil.createStreamingGeneratorWithMessages(IntentRecognitionNode.class,
								TestFixtures.createStateWith(Map.of(TRACE_THREAD_ID, id, TRACE_USAGE_VERSION, mode.version)),
								text -> Map.of("result", text),
								Mono.just(response).flux()).blockLast(Duration.ofSeconds(5));
					}
					return Map.of("result", "ok");
				}).apply(new OverAllState(), run).join();
				listener.after("node", output, run, 0L);
				service.endSpanSuccess(root, id, "ok");
				var spans = exporter.getFinishedSpans().stream()
					.filter(s -> s.getTraceId().equals(root.getSpanContext().getTraceId())).toList();
				assertEquals(5, spans.size());
				var node = spans.stream().filter(s -> "node".equals(s.getName())).findFirst().orElseThrow();
				assertEquals(root.getSpanContext().getSpanId(), node.getParentSpanId());
				var models = spans.stream().filter(s -> s.getName().startsWith("model.")).toList();
				assertEquals(3, models.size());
				for (var span : spans) {
					assertEquals(mode.version, attr(span, "metadata.usage_version"));
					if (models.contains(span)) {
						assertEquals(node.getSpanId(), span.getParentSpanId());
						assertNull(span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.total_tokens")));
						if (!nativeUsage) {
							assertEquals("span", attr(span, "type"));
							assertNull(attr(span, "usage_details"));
						}
						continue;
					}
					assertNull(attr(span, "usage_details"));
					var total = span.getAttributes().get(AttributeKey.longKey("gen_ai.usage.total_tokens"));
					if (nativeUsage) {
						assertNull(total);
						assertNotEquals("generation", attr(span, "type"));
					}
					else {
						assertEquals(30L, total);
					}
				}
				if (nativeUsage) {
					assertEquals(List.of("generation", "embedding", "generation"),
							models.stream().map(s -> attr(s, "type")).toList());
					String chatUsage = "{\"input\":10,\"output\":5,\"total\":15}";
					assertEquals(List.of(chatUsage, "{\"input\":7,\"total\":7}", chatUsage),
							models.stream().map(s -> attr(s, "usage_details")).toList());
					assertEquals("embedding_runtime", attr(models.get(1), "metadata.call_source"));
					assertEquals(3L, count(node, "model_requests"));
					assertEquals(2L, count(node, "chat_requests"));
					assertEquals(1L, count(node, "embedding_requests"));
					assertEquals(3L, count(node, "usage_complete"));
					assertEquals(27L, count(node, "known_input_tokens"));
					assertEquals(10L, count(node, "known_output_tokens"));
					assertEquals(37L, count(node, "known_total_tokens"));
					assertEquals("complete", attr(node, "metadata.usage_coverage"));
				}
			}
			finally {
				listener.finishThread(id);
				root.end();
			}
		}
		assertEquals(9, providerRequests.size());
		assertEquals(15, exporter.getFinishedSpans().size());
		assertEquals(3, exporter.getFinishedSpans().stream().map(SpanData::getTraceId).distinct().count());
	}

	private void assertNodeOrDetached(SpanData call, String online) {
		var node = exporter.getFinishedSpans().stream().filter(s -> "source-node".equals(s.getName())).findFirst().orElseThrow();
		if (online.equals(attr(call, "metadata.call_source"))) {
			assertEquals("source-node", attr(call, "metadata.agent_node"));
			assertEquals("1", attr(call, "metadata.node_attempt"));
			assertEquals(node.getSpanId(), call.getParentSpanId());
			assertEquals(node.getTraceId(), call.getTraceId());
		}
		else {
			assertNull(attr(call, "metadata.agent_node"));
			assertNull(attr(call, "metadata.node_attempt"));
			assertFalse(call.getParentSpanContext().isValid());
			assertNotEquals(node.getTraceId(), call.getTraceId());
		}
	}

	private ModelConfig connectionConfig(int id, ModelType type) {
		var entity = new ModelConfig();
		entity.setId(id);
		entity.setModelType(type);
		entity.setProvider("custom");
		entity.setModelName("admin-probe");
		entity.setBaseUrl(providerBaseUrl);
		return entity;
	}

	private DynamicModelFactory factory(boolean enabled, boolean langfuse) {
		var properties = new DataAgentProperties();
		properties.getModelObservability().setEnabled(enabled);
		var telemetry = new OpenTelemetryConfig();
		telemetry.setEnabled(langfuse);
		return new DynamicModelFactory(properties, telemetry, tracerProvider.get("factory-test"));
	}

	private ModelConfigDTO.ModelConfigDTOBuilder localConfig(String model) {
		return ModelConfigDTO.builder()
			.provider("custom")
			.baseUrl(providerBaseUrl)
			.apiKey("sk-test-key")
			.modelName(model);
	}

	private static void assertShadow(SpanData span, String operation, String model, String type, String status,
			String usageStatus) {
		assertEquals(operation, span.getName());
		assertEquals("span", attr(span, "type"));
		assertEquals(model, attr(span, "metadata.model_name"));
		assertEquals(type, attr(span, "metadata.model_type"));
		assertEquals(status, attr(span, "metadata.request_status"));
		assertEquals(usageStatus, attr(span, "metadata.usage_status"));
		assertTrue(span.getStartEpochNanos() <= span.getEndEpochNanos());
		assertNull(attr(span, "model.name"));
		assertNull(attr(span, "usage_details"));
		assertNull(attr(span, "cost_details"));
		assertNull(attr(span, "metadata.agent_node"));
		assertEquals("unknown", attr(span, "metadata.call_source"));
		assertFalse(
				span.getAttributes().asMap().keySet().stream().anyMatch(k -> k.getKey().startsWith("gen_ai.usage")));
	}

	private static String attr(SpanData span, String field) {
		return span.getAttributes().get(AttributeKey.stringKey("langfuse.observation." + field));
	}

	private HttpServer startServer(List<CapturedRequest> requests, boolean requireProxyAuthentication)
			throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> handleRequest(exchange, requests, requireProxyAuthentication));
		server.start();
		return server;
	}

	private void handleRequest(HttpExchange exchange, List<CapturedRequest> requests,
			boolean requireProxyAuthentication) throws IOException {
		String requestPath = exchange.getRequestURI().toString();
		CapturedRequest request = new CapturedRequest(requestPath,
				new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
				exchange.getRequestHeaders().getFirst("Authorization"),
				exchange.getRequestHeaders().getFirst("Proxy-Authorization"));
		requests.add(request);

		if (requireProxyAuthentication && request.proxyAuthorization() == null) {
			exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"DataAgent test proxy\"");
			exchange.sendResponseHeaders(407, -1);
			exchange.close();
			return;
		}

		boolean stream = request.body().contains("\"stream\":true");
		boolean rejected = requestPath.endsWith("/bad");
		String response = rejected ? "{\"error\":\"fixture rejected\"}"
				: stream ? streamResponse() : requestPath.contains("embeddings") ? embeddingResponse() : chatResponse();
		if (requestPath.startsWith("/d/")) {
			response = response.replace("\"prompt_tokens\": 1, \"completion_tokens\": 2, \"total_tokens\": 3",
					"\"prompt_tokens\": 10, \"completion_tokens\": 5, \"total_tokens\": 15")
				.replace("\"prompt_tokens\": 1, \"total_tokens\": 1", "\"prompt_tokens\": 7, \"total_tokens\": 7");
		}
		// 同一聊天模型的普通响应与 SSE 响应都返回相同名称，避免通过名称区分用途。
		if (request.body().contains("\"model\":\"shared-chat\"")) {
			response = response.replace("stream-provider-model", "shared-chat").replace("test-model", "shared-chat");
		}
		byte[] responseBytes = response.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
		exchange.sendResponseHeaders(rejected ? 400 : 200, responseBytes.length);
		exchange.getResponseBody().write(responseBytes);
		exchange.close();
	}

	private CapturedRequest singleProviderRequest() {
		assertEquals(1, providerRequests.size());
		return providerRequests.get(0);
	}

	private String chatResponse() {
		return """
				{
				  "id": "chatcmpl-test",
				  "object": "chat.completion",
				  "created": 1710000000,
				  "model": "test-model",
				  "choices": [{
				    "index": 0,
				    "message": {"role": "assistant", "content": "provider response"},
				    "finish_reason": "stop"
				  }],
				  "usage": {"prompt_tokens": 1, "completion_tokens": 2, "total_tokens": 3}
				}
				""";
	}

	private String embeddingResponse() {
		return """
				{
				  "object": "list",
				  "data": [{"object": "embedding", "index": 0, "embedding": [0.125, 0.875]}],
				  "model": "test-embedding-model",
				  "usage": {"prompt_tokens": 1, "total_tokens": 1}
				}
				""";
	}

	private String streamResponse() {
		return """
				data: {"id":"stream","model":"stream-provider-model","choices":[{"index":0,"delta":{"role":"assistant","content":"stream response"}}]}

				data: {"id":"stream","model":"stream-provider-model","choices":[],"usage":{"prompt_tokens":1,"completion_tokens":2,"total_tokens":3}}

				data: [DONE]

				""";
	}

	private record CapturedRequest(String path, String body, String authorization, String proxyAuthorization) {
	}

	@Test
	void journalFactoryDoesNotRequireLangfuse(@org.junit.jupiter.api.io.TempDir java.nio.file.Path path)
			throws java.io.IOException {
		var properties = new DataAgentProperties();
		properties.getRunRecording().setDirectory(path.toString());
		properties.getRunRecording().setEnabled(true);
		assertFalse(properties.getRunRecording().isInteractionsEnabled());
		var config = localConfig("chat").build();
		var telemetry = new OpenTelemetryConfig();
		var tracer = tracerProvider.get("journal");
		var store = new com.alibaba.cloud.ai.dataagent.service.run.FileRunStore(path);
		new DynamicModelFactory(properties, telemetry, tracer).createChatModel(config).call("control");
		assertTrue(store.runs().isEmpty());
		properties.getRunRecording().setInteractionsEnabled(true);
		var factory = new DynamicModelFactory(properties, telemetry, tracer);
		factory.createChatModel(config).call("recorded");
		factory.createEmbeddingModel(localConfig("embedding").build()).embed("test");
		assertEquals(2, store.runs().size());
		for (var run : store.runs()) {
			var history = store.read(run);
			assertEquals(List.of(), history.issues());
			assertEquals(1, history.events().stream().filter(e -> "MODEL_ATTEMPT_COMPLETED".equals(e.type())).count());
		}
		assertEquals(3, providerRequests.size());
		assertTrue(exporter.getFinishedSpans().isEmpty());
	}

}
