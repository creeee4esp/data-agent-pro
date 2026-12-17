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
package com.alibaba.cloud.ai.dataagent.benchmark;

import com.alibaba.cloud.ai.dataagent.benchmark.CachingChatModel.CacheStats;
import com.alibaba.cloud.ai.dataagent.benchmark.ModelComparison.Arm;
import com.alibaba.cloud.ai.dataagent.benchmark.ModelComparison.Manifest;
import com.alibaba.cloud.ai.dataagent.benchmark.ModelComparison.Model;
import com.alibaba.cloud.ai.dataagent.benchmark.ModelComparison.Price;
import com.alibaba.cloud.ai.dataagent.benchmark.BenchmarkUsageMeter.Attempt;
import com.alibaba.cloud.ai.dataagent.benchmark.BenchmarkUsageMeter.Batch;
import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ResultSetBO;
import com.alibaba.cloud.ai.dataagent.connector.accessor.Accessor;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.TableDTO;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.AiModelRegistry;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.BenchmarkMockApi;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaService;
import com.alibaba.cloud.ai.dataagent.service.schemalink.SchemaCompletionAgent;
import com.alibaba.cloud.ai.dataagent.service.schemalink.SchemaLinkRequest;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreService;
import com.alibaba.cloud.ai.dataagent.util.DatabaseUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ModelComparisonTest {

	private static final Instant TIME = Instant.parse("2026-01-02T00:00:00Z");

	private static final Price RATE = new Price("fixture-v1", "2026-01-01T00:00:00Z", "https://example.invalid/mock",
			BigDecimal.TEN, new BigDecimal("20"), BigDecimal.ONE, new BigDecimal("2"));

	private static final Model CHAT = new Model("mock", "chat-a", "local", RATE);

	private static final Model EMB = new Model("mock", "embedding-a", "local", RATE);

	private static final Arm BASE = new Arm(CHAT, EMB);

	private static final Arm CHAT_B = new Arm(new Model("mock", "chat-b", "local", RATE), EMB);

	private static final Arm EMB_B = new Arm(CHAT, new Model("mock", "embedding-b", "local", RATE));

	private static final CacheStats MISS = new CacheStats(0, 1, 0, 0L, 0L);

	@TempDir
	Path temp;

	private static Manifest plan(String axis, Arm other, List<String> ids) {
		return new Manifest(axis, "MOCK", "USD", "fixture-data", "fixture-config", "fixture-db", "fixture-prompts",
				"fixture-tools", List.of(1, 5), ids, List.of(BASE, other), TIME);
	}

	private static BenchmarkQuestion question(String id) {
		var q = new BenchmarkQuestion();
		q.setId(id);
		q.setQuestion("count orders");
		q.setGoldSql("SELECT COUNT(*) FROM orders");
		q.setAcceptableTableSets(List.of(Set.of("orders")));
		return q;
	}

	private static ResultSetBO result(String value) {
		return ResultSetBO.builder().column(List.of("n")).data(List.of(Map.of("n", value))).build();
	}

	private static Map<String, Object> answer(boolean correct, long ms) {
		var match = ResultComparator.compare(result("10"), result(correct ? "10" : "11"), false);
		var row = new HashMap<String, Object>();
		row.put("ex", match.relaxed);
		row.put("exStrict", match.strict);
		row.put("exApprox", match.approx);
		row.put("rankedTables", List.of("orders"));
		row.put("taskNanos", ms * 1_000_000);
		row.put("retrievalNanos", 500_000L);
		if (!correct) {
			row.put("failStage", "wrongSql");
		}
		return row;
	}

	private static Attempt chat(String id, Long in, Long out, Long hit, int retry) {
		boolean missing = in == null || out == null;
		return new Attempt(id, "chat", "chat-a", missing ? "error" : "success",
				missing ? "unavailable" : "provider_reported", in, out, missing ? null : in + out, hit, 5_000_000,
				retry);
	}

	@Test
	void deepSeekSelectionIsExplicitAndBoundToItsChatEndpoint() throws Exception {
		var env = Map.of("DEEPSEEK_API_KEY", "synthetic", "BENCHMARK_CHAT_API_KEY", "other");
		var base = BenchmarkConfig.from(Map.of(), env);
		assertEquals("custom", base.getChatProvider());
		assertEquals("", base.getChatModel());
		assertEquals("http://localhost:11434", base.getChatBaseUrl());
		assertEquals("other", base.getChatApiKey());
		var props = Map.of("benchmark.chat.provider", "deepseek");
		var chosen = BenchmarkConfig.from(props, env);
		assertEquals("deepseek", chosen.getChatProvider());
		assertEquals("deepseek-flash", chosen.getChatModel());
		assertEquals("https://api.deepseek.com", chosen.getChatBaseUrl());
		assertEquals("/chat/completions", chosen.getChatCompletionsPath());
		assertEquals("qwen3-embedding:0.6b", chosen.getEmbeddingModel());
		assertEquals("http://localhost:11434", chosen.getEmbeddingBaseUrl());
		assertTrue("synthetic".equals(chosen.getChatApiKey()));
		assertThrows(IllegalStateException.class,
				() -> BenchmarkConfig.from(props, Map.of("BENCHMARK_CHAT_API_KEY", "other")));
		assertThrows(IllegalStateException.class, () -> BenchmarkConfig.from(props, Map.of("DEEPSEEK_API_KEY", "  ")));
		assertThrows(IllegalArgumentException.class, () -> BenchmarkConfig.from(
				Map.of("benchmark.chat.provider", "deepseek", "benchmark.chat.base-url", "https://mock.invalid"), env));
		assertThrows(IllegalArgumentException.class, () -> new ModelComparisonBenchmarkIT.Profile("other", "model",
				"https://mock.invalid", "DEEPSEEK_API_KEY", null));
		assertThrows(IllegalArgumentException.class, () -> new ModelComparisonBenchmarkIT.Profile("deepseek",
				"deepseek-flash", "https://mock.invalid", "DEEPSEEK_API_KEY", null));
		var profile = new ModelComparisonBenchmarkIT.Profile("deepseek", "deepseek-flash", "https://api.deepseek.com",
				"DEEPSEEK_API_KEY", null);
		assertThrows(IllegalArgumentException.class,
				() -> new ModelComparisonBenchmarkIT.Plan("USD", List.of(), List.of(profile)));
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void deepSeekPlanUsesFactoryAndP1WithInMemoryHttpOnly(CapturedOutput output) throws Exception {
		// 替换网络传输，保留工厂、拦截器、Spring AI 序列化和真实 Usage/评测 采集路径。
		var json = new ObjectMapper();
		var plan = json.readValue(Path.of("src/test/resources/model-comparison-deepseek.json").toFile(),
				ModelComparisonBenchmarkIT.Plan.class);
		var profile = plan.chat().get(0);
		String synthetic = java.util.UUID.randomUUID().toString();
		var config = profile.chatConfig(BenchmarkConfig.from(Map.of(), Map.of()),
				Map.of("DEEPSEEK_API_KEY", synthetic));
		assertEquals(config.getEmbeddingModel(), plan.embedding().get(0).id());
		assertEquals(config.getEmbeddingBaseUrl(), plan.embedding().get(0).baseUrl());
		assertNull(plan.embedding().get(0).keyEnv());
		assertFalse(config.toString().contains(synthetic));
		assertFalse(json.writeValueAsString(config).contains(synthetic));
		URI endpoint = URI.create("https://api.deepseek.com/chat/completions");
		var sent = new MockClientHttpRequest(HttpMethod.POST, endpoint);
		String body = """
				{"id":"test","model":"deepseek-flash","choices":[{"index":0,"finish_reason":"stop",
				"message":{"role":"assistant","content":"OK"}}],"usage":{"prompt_tokens":7,
				"completion_tokens":1,"total_tokens":8,"prompt_cache_hit_tokens":2,"prompt_cache_miss_tokens":5,
				"prompt_tokens_details":{"cached_tokens":2}}}
				""";
		var reply = new MockClientHttpResponse(body.getBytes(StandardCharsets.UTF_8), HttpStatus.OK);
		reply.getHeaders().setContentType(MediaType.APPLICATION_JSON);
		sent.setResponse(reply);
		var meter = new BenchmarkUsageMeter();
		try (var http = mockConstruction(JdkClientHttpRequestFactory.class,
				(factory, context) -> when(factory.createRequest(endpoint, HttpMethod.POST)).thenReturn(sent))) {
			var model = BenchmarkEnvironment.chatModel(config, true, meter.factory(new DataAgentProperties()));
			var delegate = ReflectionTestUtils.getField(model, "delegate");
			var api = ReflectionTestUtils.getField(delegate, "openAiApi");
			var rest = ReflectionTestUtils.getField(api, "restClient");
			assertEquals(1, http.constructed().size());
			assertTrue(http.constructed().get(0) == ReflectionTestUtils.getField(rest, "clientRequestFactory"));
			org.mockito.Mockito.verify(http.constructed().get(0)).setReadTimeout(java.time.Duration.ofMinutes(3));
			assertTrue(ReflectionTestUtils.getField(delegate,
					"retryTemplate") == org.springframework.ai.retry.RetryUtils.DEFAULT_RETRY_TEMPLATE);
			assertEquals("DEEPSEEK", String.valueOf(ReflectionTestUtils.getField(api, "streamUsageContract")));
			assertEquals("OK", ChatClient.create(model).prompt().user("Reply OK.").call().content());
			org.mockito.Mockito.verify(http.constructed().get(0)).createRequest(endpoint, HttpMethod.POST);
			assertTrue(("Bearer " + synthetic).equals(sent.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)));
			var request = json.readTree(sent.getBodyAsString());
			assertEquals("deepseek-flash", request.required("model").asText());
			assertEquals("Reply OK.", request.at("/messages/0/content").asText());
			assertFalse(request.required("stream").booleanValue());
			assertEquals(0.0, request.required("temperature").doubleValue());
			assertEquals(16000, request.required("max_tokens").intValue());
			assertEquals("disabled", request.at("/thinking/type").asText());
			assertFalse(sent.getBodyAsString().contains(synthetic));
			var calls = meter.drain().attempts();
			assertEquals(1, calls.size());
			assertEquals("provider_reported", calls.get(0).usage());
			assertEquals(7L, calls.get(0).input());
			assertEquals(1L, calls.get(0).output());
			assertEquals(8L, calls.get(0).total());
			assertEquals(2L, calls.get(0).cachedInput());
			assertTrue(calls.get(0).nanos() > 0);
			var arm = new Arm(profile.descriptor(), plan.embedding().get(0).descriptor());
			assertEquals("deepseek", arm.chat().provider());
			assertEquals(arm.chat().id(), calls.get(0).model());
			assertEquals("unavailable", ModelComparison.usage(calls, arm, TIME).costStatus());
			BenchmarkReportWriter.writeFiles(temp, Map.of("arm", arm, "attempts", calls), arm.chat().id());
			assertFalse(Files.readString(temp.resolve("report.json")).contains(synthetic));
			assertFalse(Files.readString(temp.resolve("summary.md")).contains(synthetic));
			assertFalse(output.getAll().contains(synthetic));
		}
		finally {
			meter.shutdownMeter();
		}
	}

	@Test
	void discountsAreSubsetsOfInputAndEstimatesNeedEvidence() {
		var call = chat("one", 100L, 20L, 40L, 0);
		var embedding = new Attempt("e", "embedding", "embedding-a", "success", "provider_reported", 30L, null, 30L,
				null, 100, 0);
		var usage = ModelComparison.usage(List.of(call, embedding), BASE, TIME);
		assertEquals(150L, usage.total());
		assertEquals(100L, usage.input());
		assertEquals(30L, usage.embeddingInput());
		assertEquals(40L, usage.providerCachedInput());
		assertEquals(0, new BigDecimal("0.0011").compareTo(usage.cost()));
		assertEquals("estimated", usage.costStatus());
		assertNull(RATE.estimate(call, Instant.EPOCH));
		assertNull(RATE.estimate(chat("unknown-cache", 10L, 1L, null, 0), TIME));
		assertNull(ModelComparison.usage(List.of(call), new Arm(new Model("mock", "chat-a", "local", null), EMB), TIME)
			.cost());
		assertNull(ModelComparison.usage(List.of(call), CHAT_B, TIME).cost());
		assertThrows(IllegalArgumentException.class, () -> ModelComparison.usage(List.of(call, call), BASE, TIME));
	}

	@Test
	void missingUsageIsNotZeroAndRetriesAreNotNewRounds() {
		var m = plan("chat", CHAT_B, List.of("a"));
		var calls = List.of(chat("a", 0L, 0L, 0L, 0), chat("b", null, null, null, 0), chat("c", 3L, 4L, 0L, 1));
		var row = ModelComparison.row(m, BASE, question("a"), answer(true, 31), new Batch(calls, 2), MISS);
		assertEquals(1L, row.modelCalls());
		assertEquals(2L, row.chatRounds());
		assertEquals(3L, row.httpAttempts());
		assertEquals(1L, row.retries());
		assertEquals(2L, row.toolExecutions());
		assertNull(row.usage().cost());
		assertNull(row.usage().input());
		assertEquals(0L, ModelComparison.usage(calls.subList(0, 1), BASE, TIME).input());
		var summary = ModelComparison.summarize(m, BASE, List.of(row));
		assertEquals(1.0 / 3, summary.requestFailureRate());
		assertEquals(1.0 / 3, summary.missingUsageRate());
		assertEquals(0.0, summary.taskFailureRate());
		assertEquals(5.0, summary.request().meanMs());
		assertEquals(31.0, summary.task().p95Ms());
	}

	@Test
	void clientReplayHasNoProviderCostOrLatency() {
		var m = plan("chat", CHAT_B, List.of("a"));
		var replay = new CacheStats(1, 0, 1_000_000L, 100L, 20L);
		var row = ModelComparison.row(m, BASE, question("a"), answer(true, 5), new Batch(List.of(), 0), replay);
		var s = ModelComparison.summarize(m, BASE, List.of(row));
		assertEquals(0L, s.httpAttempts());
		assertEquals(100L, row.replayed_usage().input());
		assertEquals(BigDecimal.ZERO, s.usage().cost());
		assertEquals("no_requests", s.usage().costStatus());
		assertNull(s.request());
		assertNull(s.requestFailureRate());
		assertEquals(1.0, s.replayPerHitQuestion().meanMs());
	}

	@Test
	void executionAndWrongAnswersAreNotApiFailures() {
		var m = plan("chat", CHAT_B, List.of("a", "b", "c"));
		var sql = answer(false, 10);
		sql.put("execError", "mock");
		sql.put("failStage", "execute");
		var a = ModelComparison.row(m, BASE, question("a"), sql, new Batch(List.of(chat("1", 10L, 2L, 0L, 0)), 0),
				MISS);
		var b = ModelComparison.row(m, BASE, question("b"), answer(false, 6),
				new Batch(List.of(chat("2", 10L, 2L, 0L, 0)), 0), MISS);
		var c = ModelComparison.row(m, BASE, question("c"), answer(true, 2),
				new Batch(List.of(chat("3", 10L, 2L, 0L, 0)), 0), MISS);
		var s = ModelComparison.summarize(m, BASE, List.of(a, b, c));
		assertEquals(0.0, s.requestFailureRate());
		assertEquals(1.0 / 3, s.sqlFailureRate());
		assertEquals(1.0 / 3, s.wrongResultRate());
		assertEquals(1.0 / 3, s.ex());
		assertEquals(0, new BigDecimal("0.00042").compareTo(s.costPerCorrectEx()));
		assertEquals(0, new BigDecimal("0.00014").compareTo(s.successfulTaskAverageCost()));
		assertEquals(6.0, s.task().p50Ms());
		assertEquals(10.0, s.task().p95Ms());
		assertThrows(IllegalArgumentException.class, () -> ModelComparison.summarize(m, BASE, List.of(b, a, c)));
	}

	@Test
	void cannotChangeBothModelsOrRepeatQuestions() {
		assertThrows(IllegalArgumentException.class,
				() -> plan("chat", new Arm(CHAT_B.chat(), EMB_B.embedding()), List.of("a")));
		assertThrows(IllegalArgumentException.class, () -> plan("embedding", CHAT_B, List.of("a")));
		assertThrows(IllegalArgumentException.class, () -> plan("chat", CHAT_B, List.of("a", "a")));
		assertThrows(IllegalArgumentException.class, () -> plan("chat", BASE, List.of("a")));
		assertThrows(IllegalArgumentException.class, () -> new ModelComparisonBenchmarkIT.Profile("mock", "test",
				"https://user:password@example.invalid/?secret=x", null, null)
			.descriptor());
	}

	@Test
	void pairedReportsKeepBothAxesSeparateAndUseTheSameIds() throws Exception {
		var json = new ObjectMapper();
		List<String> ids = List.of("fixture-1", "fixture-2", "fixture-3");
		String data = ModelComparisonBenchmarkIT
			.hash(json.writeValueAsBytes(ids.stream().map(ModelComparisonTest::question).toList()));
		for (var fixture : List.of(plan("chat", CHAT_B, ids), plan("embedding", EMB_B, ids))) {
			String config = ModelComparisonBenchmarkIT.hash(json.writeValueAsBytes(
					List.of(fixture.axis(), fixture.arms(), fixture.ks(), fixture.currency(), data, "synthetic-v1")));
			var m = new Manifest(fixture.axis(), "MOCK", fixture.currency(), data, config, "not_applicable",
					"not_applicable", "not_applicable", fixture.ks(), ids, fixture.arms(), TIME);
			var comparison = new ModelComparison(m);
			for (var arm : m.arms()) {
				var rows = new ArrayList<ModelComparison.Row>();
				for (int i = 0; i < ids.size(); i++) {
					boolean baseline = arm.equals(BASE);
					String id = ids.get(i);
					var result = answer(i < (baseline ? 2 : 1), (baseline ? 40 : 30) + i);
					if (i == 2 || arm.equals(EMB_B) && i == 1) {
						result.put("rankedTables", List.of("other"));
						result.put("failStage", "recall");
					}
					long input = arm.equals(CHAT_B) ? 30 : 50;
					long vectors = arm.equals(EMB_B) ? 10 : 20;
					String call = m.axis() + "-" + (baseline ? "a-" : "b-") + id;
					var chat = new Attempt(call, "chat", arm.chat().id(), "success", "provider_reported", input, 5L,
							input + 5, 0L, 20_000_000, 0);
					var embedding = new Attempt("e-" + call, "embedding", arm.embedding().id(), "success",
							"provider_reported", vectors, null, vectors, null, 500_000, 0);
					rows.add(ModelComparison.row(m, arm, question(id), result, new Batch(List.of(chat, embedding), 0),
							MISS));
				}
				comparison.add(arm, rows);
			}
			var root = Boolean.parseBoolean(BenchmarkConfig.option(System.getProperties(),
					"benchmark.model-comparison.mockReport", "benchmark.p4.mockReport", "false"))
							? ModelComparisonBenchmarkIT.OUTPUT : temp;
			Path dir = comparison.write(root, Map.of(), Map.of("synthetic", true));
			var report = json.readTree(dir.resolve("report.json").toFile());
			assertEquals("MOCK", report.at("/manifest/mode").asText());
			assertTrue(report.at("/manifest/configHash").asText().matches("[0-9a-f]{64}"));
			assertEquals(data, report.at("/manifest/datasetHash").asText());
			assertEquals(3, report.path("pairedIds").size());
			assertEquals(2, report.path("results").size());
			assertEquals(-1.0 / 3, report.at("/results/1/deltaEx").doubleValue());
			assertTrue(report.at("/results/1/deltaCost").decimalValue().signum() < 0);
			assertEquals("fixture-3", report.at("/results/1/questions/2/id").asText());
			assertEquals(2.0 / 3, report.at("/results/0/summary/recall/1").asDouble());
			assertTrue(Files.readString(dir.resolve("summary.md")).contains("费用下降且 EX 下降"));
		}
	}

	private static String response(String content) throws Exception {
		return new ObjectMapper().writeValueAsString(Map.of("model", "chat-a", "id", "fixture", "choices",
				List.of(Map.of("index", 0, "finish_reason", "stop", "message",
						Map.of("role", "assistant", "content", content))),
				"usage", Map.of("prompt_tokens", 3, "completion_tokens", 1, "total_tokens", 4, "prompt_tokens_details",
						Map.of("cached_tokens", 1))));
	}

	@Test
	void p3ToolAndP1EmbeddingNeverCountAsAdditionalChatOrReplay() throws Exception {
		var meter = new BenchmarkUsageMeter();
		try {
			var rest = RestClient.builder();
			var server = MockRestServiceServer.bindTo(rest).build();
			String url = "https://mock.invalid/v1/chat/completions";
			String proposal = """
					{"id":"a","model":"chat-a","choices":[{"index":0,"finish_reason":"tool_calls","message":{
					"role":"assistant","tool_calls":[{"id":"x","type":"function","function":{
					"name":"expand_family","arguments":"{\\"familyId\\":\\"orders\\"}"}}]}}],
					"usage":{"prompt_tokens":7,"completion_tokens":2,"total_tokens":9}}
					""";
			server.expect(requestTo(url)).andRespond(withSuccess(proposal, MediaType.APPLICATION_JSON));
			server.expect(requestTo(url))
				.andRespond(withSuccess(response("{\"tables\":[\"orders\"]}"), MediaType.APPLICATION_JSON));
			server.expect(requestTo("https://mock.invalid/v1/embeddings"))
				.andRespond(withSuccess(
						"""
								{"model":"embedding-a","data":[{"index":0,"embedding":[0.5]}],"usage":{"prompt_tokens":6,"total_tokens":6}}
								""",
						MediaType.APPLICATION_JSON));
			var api = BenchmarkMockApi.create(rest, meter.tracer());
			var delegate = OpenAiChatModel.builder()
				.openAiApi(api)
				.defaultOptions(OpenAiChatOptions.builder().model("chat-a").build())
				.build();
			var chat = new CachingChatModel(delegate, "chat-a", temp, false, "mock", true);
			var registry = mock(AiModelRegistry.class);
			when(registry.getChatClient()).thenReturn(ChatClient.create(chat));
			var vectors = mock(AgentVectorStoreService.class);
			when(vectors.getDocumentsOnlyByFilter(any(), any()))
				.thenReturn(List.of(new Document("ok", Map.of("name", "orders"))));
			var properties = new DataAgentProperties();
			meter.factory(properties);
			var agent = new SchemaCompletionAgent(registry, mock(SchemaService.class), vectors,
					mock(DatabaseUtil.class), properties);
			var request = SchemaLinkRequest.builder().agentId("1").datasourceId(1).canonicalQuery("orders").build();
			assertEquals(List.of("orders"), agent.complete(request, List.of(), List.of("warm")));
			api.embeddings(
					new org.springframework.ai.openai.api.OpenAiApi.EmbeddingRequest<>(List.of("x"), "embedding-a"));
			server.verify();
			var batch = meter.drain();
			assertEquals("success", batch.completion());
			assertEquals(1, batch.tools().size());
			var tool = batch.tools().get(0);
			assertEquals("expand_family", tool.name());
			assertEquals(1L, tool.round());
			assertEquals(batch.attempts().get(0).id(), tool.modelCallId());
			assertEquals("success", tool.status());
			assertEquals("accepted", tool.delivery());
			assertTrue(tool.executionNs() >= 0);
			assertNull(meter.completionStatus());
			assertTrue(meter.drain().tools().isEmpty());
			var row = ModelComparison.row(plan("chat", CHAT_B, List.of("a")), BASE, question("a"), answer(true, 30),
					batch, chat.drainCacheStats());
			assertEquals(1, row.toolExecutions());
			assertEquals(2, row.chatRounds());
			assertEquals(2, row.modelCalls());
			assertEquals(3, row.httpAttempts());
			assertEquals(19L, row.usage().total());
			assertEquals(6L, row.usage().embeddingInput());
			assertEquals(10L, row.usage().input());
		}
		finally {
			meter.shutdownMeter();
		}
	}

	@Test
	void rejectedSqlAndUnavailableReferenceAreNotWrongAnswersOrDatabaseExecutionErrors() {
		var m = plan("chat", CHAT_B, List.of("a"));
		var result = answer(false, 10);
		result.put("execError", "not allowed");
		result.put("sqlRejected", true);
		var row = ModelComparison.row(m, BASE, question("a"), result, new Batch(List.of(), 0), MISS);
		assertFalse(row.sqlFailed());
		assertTrue(row.taskFailed());
		assertFalse(row.wrongResult());
		result.remove("execError");
		result.remove("sqlRejected");
		result.put("referenceUnavailable", true);
		assertThrows(IllegalStateException.class,
				() -> ModelComparison.row(m, BASE, question("a"), result, new Batch(List.of(), 0), MISS));
	}

	@Test
	void realBenchmarkAndSpringRetryUseOnlyMockHttpAndMockDatabase() throws Exception {
		// 走原有选表、SQL 生成、结果比较和 P1 采集路径。第一次 503 后重试，不能增加逻辑调用数。
		var meter = new BenchmarkUsageMeter();
		var other = new BenchmarkUsageMeter();
		try {
			var rest = RestClient.builder();
			var server = MockRestServiceServer.bindTo(rest).build();
			String url = "https://mock.invalid/v1/chat/completions";
			server.expect(requestTo(url)).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
			server.expect(requestTo(url)).andRespond(withSuccess(response("[\"orders\"]"), MediaType.APPLICATION_JSON));
			server.expect(requestTo(url))
				.andRespond(withSuccess(response("SELECT COUNT(*) FROM orders"), MediaType.APPLICATION_JSON));
			var api = BenchmarkMockApi.create(rest, meter.tracer());
			var delegate = OpenAiChatModel.builder()
				.openAiApi(api)
				.defaultOptions(OpenAiChatOptions.builder().model("chat-a").build())
				.retryTemplate(RetryTemplate.builder().maxAttempts(2).noBackoff().build())
				.build();
			var chat = new CachingChatModel(delegate, "chat-a", temp, false, "mock", true);
			var registry = mock(AiModelRegistry.class);
			when(registry.getChatClient()).thenReturn(ChatClient.create(chat));
			var env = mock(BenchmarkEnvironment.class);
			when(env.getChatModel()).thenReturn(chat);
			when(env.getAiModelRegistry()).thenReturn(registry);
			var schema = mock(SchemaService.class);
			when(env.getSchemaService()).thenReturn(schema);
			when(schema.getTableDocumentsByDatasource(1, "count orders"))
				.thenReturn(List.of(new Document("orders", Map.of("name", "orders"))));
			doAnswer(inv -> {
				var table = new TableDTO();
				table.setName("orders");
				inv.getArgument(3, SchemaDTO.class).setTable(new ArrayList<>(List.of(table)));
				return null;
			}).when(schema).buildSchemaFromDocuments(any(), any(), any(), any());
			var db = mock(DatabaseUtil.class);
			when(env.getDatabaseUtil()).thenReturn(db);
			when(db.getAgentDbConfig(null))
				.thenReturn(DbConfigBO.builder().dialectType("mysql").schema("fixture").build());
			var accessor = mock(Accessor.class);
			when(db.getAgentAccessor(null)).thenReturn(accessor);
			when(accessor.executeSqlAndReturnObject(any(), any())).thenReturn(result("10"));
			var m = plan("chat", CHAT_B, List.of("a"));
			var row = ModelComparisonBenchmarkIT.run(m, BASE, List.of(question("a")), env, meter).get(0);
			server.verify();
			assertTrue(row.exStrict());
			assertTrue(row.exApprox());
			assertTrue(row.ex());
			assertEquals(2, row.modelCalls());
			assertEquals(2, row.chatRounds());
			assertEquals(3, row.httpAttempts());
			assertEquals(List.of(0, 1, 0), row.attempts().stream().map(Attempt::retry).toList());
			assertEquals(1L, row.attempts().get(1).cachedInput());
			assertNull(row.usage().cost());
			assertTrue(other.drain().attempts().isEmpty());
			assertTrue(meter.drain().attempts().isEmpty());
			assertFalse(new DataAgentProperties().getModelObservability().isEnabled());
		}
		finally {
			meter.shutdownMeter();
			other.shutdownMeter();
		}
	}

}
