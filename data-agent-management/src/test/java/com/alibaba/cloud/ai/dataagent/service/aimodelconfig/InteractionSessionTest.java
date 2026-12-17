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

import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.run.FileRunStore;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Event;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.fasterxml.jackson.databind.JsonNode;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.model.ModelOptionsUtils;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class InteractionSessionTest {

	@TempDir
	Path directory;

	private final RestClient.Builder rest = RestClient.builder();

	private final MockRestServiceServer server = MockRestServiceServer.bindTo(rest).build();

	private final String base = "https://synthetic.invalid";

	private WebClient.Builder web = WebClient.builder()
		.exchangeFunction(req -> Mono.error(new AssertionError("unexpected stream")));

	static RunJournal journal(Path path) {
		var properties = new DataAgentProperties();
		properties.getRunRecording().setEnabled(true);
		properties.getRunRecording().setInteractionsEnabled(true);
		properties.getRunRecording().setDirectory(path.toString());
		return new RunJournal(properties);
	}

	private UsageObservedOpenAiApi api() {
		return new UsageObservedOpenAiApi(base, new SimpleApiKey("synthetic-only"), new HttpHeaders(), "/chat",
				"/embed", rest, web, RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER, null,
				UsageObservedOpenAiApi.StreamUsageContract.DEEPSEEK);
	}

	private ChatModel model(RunJournal journal) {
		var options = OpenAiChatOptions.builder().model("test").temperature(0.25).maxTokens(200).build();
		options.setExtraBody(Map.of("thinking", Map.of("type", "disabled")));
		return InteractionSession.chat(journal, "deepseek",
				OpenAiChatModel.builder()
					.openAiApi(api())
					.defaultOptions(options)
					.toolCallingManager(JournalTools.manager())
					.retryTemplate(RetryTemplate.builder().maxAttempts(3).build())
					.build());
	}

	static final class Lookup {

		@Tool(resultConverter = JournalTools.ResultConverter.class, description = "return a synthetic label")
		public String lookup(String code) {
			return "label-" + code;
		}

	}

	private String proposal(String id) {
		return """
				{"id":"%s","type":"function","function":{"name":"lookup","arguments":"{\\"code\\":\\"%s\\"}"}}
				""".formatted(id, id);
	}

	private void answer(String tools) {
		String message = tools == null ? "\"content\":\"finished\"" : "\"tool_calls\":[" + tools + "]";
		server.expect(requestTo(base + "/chat"))
			.andRespond(
					withSuccess(
							"""
									{"id":"resp","model":"test-v2","choices":[{"index":0,"finish_reason":"%s","message":{"role":"assistant",%s}}],
									"usage":{"prompt_tokens":10,"completion_tokens":3,"total_tokens":13,"prompt_cache_hit_tokens":6,
									"prompt_cache_miss_tokens":4,"completion_tokens_details":{"reasoning_tokens":0}}}
									"""
								.formatted(tools == null ? "stop" : "tool_calls", message),
							MediaType.APPLICATION_JSON));
	}

	private List<Event> history() throws IOException {
		var store = new FileRunStore(directory);
		assertEquals(1, store.runs().size());
		var history = store.read(store.runs().get(0));
		assertEquals(List.of(), history.issues());
		return history.events();
	}

	private JsonNode load(Event e, RunStore.Payload ref) throws IOException {
		byte[] bytes = new FileRunStore(directory).load(e.runId(), ref);
		assertEquals(ref.bytes(), bytes.length);
		return ModelOptionsUtils.OBJECT_MAPPER.readTree(bytes);
	}

	private List<Event> events(String type) throws IOException {
		return history().stream().filter(e -> e.type().equals(type)).toList();
	}

	@Test
	void threeRoundsWithTwoThenOneToolReloadAndJoinByIds() throws IOException {
		var journal = journal(directory);
		answer(proposal("a") + "," + proposal("b"));
		answer(proposal("c"));
		answer(null);
		var execution = journal.start("test", false, "graph", null, "question");
		var node = execution.enter("recall", "recall", Map.of());
		try (var scope = node.context(Context.current()).makeCurrent()) {
			var result = ChatClient.create(model(journal))
				.prompt()
				.system("sys")
				.user("query")
				.tools(new Lookup())
				.call()
				.content();
			assertEquals("finished", result);
		}
		node.end(Status.COMPLETED, null, "finished");
		execution.finish(Status.COMPLETED, null, null);
		server.verify();
		var history = history();
		var proposals = events("TOOL_CALL_PROPOSED");
		var requests = events("MODEL_ATTEMPT_STARTED");
		var results = events("TOOL_EXECUTION_COMPLETED");
		assertEquals(3, requests.size());
		assertEquals(3, events("MODEL_CALL_COMPLETED").size());
		assertEquals(3, proposals.size());
		assertEquals(3, results.size());
		assertEquals(3, events("TOOL_ARGUMENTS_PARSED").size());
		assertEquals(3, results.stream().map(e -> e.interaction().toolExecutionId()).distinct().count());
		assertEquals(3, requests.stream().map(e -> e.interaction().modelCallId()).distinct().count());
		assertEquals(3, requests.stream().map(e -> e.interaction().modelAttemptId()).distinct().count());
		// 第三轮携带前两轮历史，两次出现的同一结果不能当成第二次工具执行。
		assertEquals(5, events("TOOL_RESULT_DELIVERY_COMPLETED").size());
		assertEquals(requests.get(1).interaction().modelCallId(),
				events("TOOL_RESULT_DELIVERY_COMPLETED").get(0).interaction().receiverCallId());
		for (int i = 0; i < 3; i++) {
			var proposal = proposals.get(i);
			String id = List.of("a", "b", "c").get(i);
			assertEquals(requests.get(i == 2 ? 1 : 0).interaction().modelCallId(),
					proposal.interaction().modelCallId());
			assertEquals(id, load(proposal, proposal.input()).path("provider_tool_call_id").asText());
			assertEquals(proposal.interaction().toolCallId(), results.get(i).interaction().toolCallId());
			var raw = events("TOOL_RAW_RESULT").get(i);
			assertEquals("label-" + id, load(raw, raw.output()).asText());
			assertEquals(results.get(i).interaction().toolExecutionId(), raw.interaction().toolExecutionId());
			assertEquals("\"label-" + id + "\"", load(results.get(i), results.get(i).output()).asText());
		}
		long sequence = 0;
		int total = 0;
		for (var event : history) {
			assertEquals(++sequence, event.sequenceNo());
			assertEquals(history.get(0).executionId(), event.executionId());
			if (event.interaction() == null)
				continue;
			assertEquals(2, event.interaction().schemaVersion());
			assertEquals(history.get(3).node(), event.node());
			assertNotNull(event.parentEventId());
			if (event.type().equals("MODEL_ATTEMPT_COMPLETED")) {
				var body = load(event, event.output());
				assertEquals("provider_reported", body.path("usage_status").asText());
				assertEquals(6, body.at("/response/usage/prompt_cache_hit_tokens").intValue());
				assertEquals(4, body.at("/response/usage/prompt_cache_miss_tokens").intValue());
				assertTrue(body.at("/response/usage/completion_tokens_details/reasoning_tokens").isInt());
				total += body.at("/response/usage/total_tokens").asInt();
			}
		}
		assertEquals(39, total);
		var first = load(requests.get(0), requests.get(0).input()).path("request");
		assertEquals("lookup", first.at("/tools/0/function/name").asText());
		assertEquals("sys", first.at("/messages/0/content").asText());
		assertEquals("query", first.at("/messages/1/content").asText());
		assertEquals(0.25, first.path("temperature").asDouble());
		assertEquals(200, first.path("max_tokens").intValue());
		assertEquals("disabled", first.at("/thinking/type").asText());
		assertTrue(load(requests.get(2), requests.get(2).input()).toString().contains("label-c"));
	}

	@Test
	void failedDeliveryAndRetriesKeepOneLogicalRound() throws IOException {
		answer(proposal("a"));
		for (var code : List.of(HttpStatus.SERVICE_UNAVAILABLE, HttpStatus.GATEWAY_TIMEOUT)) {
			server.expect(requestTo(base + "/chat")).andRespond(withStatus(code).body("password=omitted"));
		}
		answer(null);
		assertEquals("finished",
				ChatClient.create(model(journal(directory)))
					.prompt()
					.user("query")
					.tools(new Lookup())
					.call()
					.content());
		server.verify();
		var attempts = events("MODEL_ATTEMPT_STARTED");
		assertEquals(4, attempts.size());
		assertEquals(List.of(1, 1, 2, 3), attempts.stream().map(e -> e.interaction().attemptNo()).toList());
		assertEquals(2, attempts.stream().map(e -> e.interaction().modelCallId()).distinct().count());
		assertEquals(List.of(503, 504),
				events("MODEL_ATTEMPT_FAILED").stream().map(e -> e.interaction().httpStatus()).toList());
		assertEquals(2, events("TOOL_RESULT_DELIVERY_FAILED").size());
		assertEquals(1, events("TOOL_RESULT_DELIVERY_COMPLETED").size());
		assertEquals(1, events("TOOL_EXECUTION_COMPLETED").size());
	}

	@Test
	void embeddingRecordsInputVectorAndUnavailableUsage() throws IOException {
		server.expect(requestTo(base + "/embed")).andRespond(withSuccess("""
				{"model":"vector-v1","data":[{"embedding":[0.5,0.25],"index":0}]}
				""", MediaType.APPLICATION_JSON));
		var model = InteractionSession.embedding(journal(directory), "ollama", "vector",
				new OpenAiEmbeddingModel(api(), MetadataMode.EMBED,
						OpenAiEmbeddingOptions.builder().model("vector").build(),
						RetryTemplate.builder().maxAttempts(1).build()));
		assertArrayEquals(new float[] { 0.5f, 0.25f }, model.embed("synthetic"));
		var start = events("MODEL_ATTEMPT_STARTED").get(0);
		var end = events("MODEL_ATTEMPT_COMPLETED").get(0);
		var call = events("MODEL_CALL_STARTED").get(0);
		assertEquals("ollama", load(call, call.input()).path("provider").asText());
		assertEquals("synthetic", load(start, start.input()).at("/request/input/0").asText());
		assertEquals(1, load(start, start.input()).path("input_count").asInt());
		var output = load(end, end.output());
		assertEquals("unavailable", output.path("usage_status").asText());
		assertEquals(2, output.path("dimensions").asInt());
		assertEquals(0.25, output.at("/response/data/0/embedding/1").asDouble());
	}

	private void stream(String frames) {
		web = WebClient.builder()
			.exchangeFunction(req -> Mono.just(ClientResponse.create(HttpStatus.OK)
				.header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
				.body(frames)
				.build()));
	}

	@Test
	void fragmentedToolArgumentsThroughParentSseDecoder() throws IOException {
		stream("""
				data: {"id":"s","model":"test","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"t","type":"function","function":{"name":"lookup","arguments":"{\\"code\\":"}}]}}]}

				data: {"id":"s","model":"test","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\\"ok\\"}"}}]}}]}

				data: {"id":"s","model":"test","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}

				data: [DONE]

				""");
		var options = OpenAiChatOptions.builder().internalToolExecutionEnabled(false).build();
		model(journal(directory)).stream(new org.springframework.ai.chat.prompt.Prompt("query", options))
			.collectList()
			.block();
		var parsed = events("TOOL_ARGUMENTS_PARSED").get(0);
		assertEquals("ok", load(parsed, parsed.output()).path("code").asText());
		var end = events("MODEL_ATTEMPT_COMPLETED").get(0);
		assertEquals(3, load(end, end.output()).path("chunk_count").asInt());
		assertEquals(3, load(end, end.output()).at("/response/usage/total_tokens").asInt());
		assertEquals(0, events("TOOL_EXECUTION_STARTED").size());
	}

	@Test
	void prematureEofIsNotNormalCompletion() throws IOException {
		stream("""
				data: {"id":"s","model":"test","choices":[{"index":0,"delta":{"role":"assistant","content":"unfinished"}}]}

				""");
		model(journal(directory)).stream("question").collectList().block();
		var end = events("MODEL_ATTEMPT_INTERRUPTED").get(0);
		assertEquals("unfinished", load(end, end.output()).at("/response/choices/0/message/content").asText());
		assertEquals("unavailable", load(end, end.output()).path("usage_status").asText());
		assertEquals(0, events("MODEL_CALL_COMPLETED").size());
	}

	@Test
	void requestAndResponseBeyondPreviewLimitAndReasoningIsNeverPersisted() throws IOException {
		String text = "x".repeat(160000);
		server.expect(requestTo(base + "/chat")).andRespond(withSuccess("""
				{"id":"r","model":"test","choices":[{"index":0,"finish_reason":"stop",
				"message":{"role":"assistant","content":"%s","reasoning_content":"must-not-save"}}]}
				""".formatted(text), MediaType.APPLICATION_JSON));
		assertEquals(text, model(journal(directory)).call(text));
		var request = events("MODEL_ATTEMPT_STARTED").get(0);
		assertEquals(text, load(request, request.input()).at("/request/messages/0/content").asText());
		var end = events("MODEL_ATTEMPT_COMPLETED").get(0);
		assertEquals(RunStore.Capture.REDACTED, end.output().status());
		assertFalse(load(end, end.output()).toString().contains("must-not-save"));
		assertEquals(text, load(end, end.output()).at("/response/choices/0/message/content").asText());
	}

	@Test
	void rejectedToolNameIsNotRecordedAsExecuted() throws IOException {
		answer(proposal("a").replace("lookup", "absent"));
		var prompt = ChatClient.create(model(journal(directory))).prompt().user("query").tools(new Lookup());
		assertThrows(IllegalStateException.class, () -> prompt.call().content());
		assertEquals(1, events("TOOL_RESOLUTION_ERROR").size());
		assertTrue(events("TOOL_EXECUTION_STARTED").isEmpty());
	}

	@Test
	void cancelledBeforeUpstreamSubscriptionDoesNotInventAttempts() throws IOException {
		web = WebClient.builder().exchangeFunction(req -> Mono.never());
		reactor.test.StepVerifier.create(model(journal(directory)).stream("question")).thenCancel().verify();
		assertEquals(Status.CANCELLED, events("EXECUTION_ENDED").get(0).status());
		assertTrue(events("MODEL_ATTEMPT_STARTED").isEmpty());
	}

	@Test
	void cancelledStreamStopsAtOneAttempt() throws IOException {
		var subscribed = new java.util.concurrent.atomic.AtomicBoolean();
		var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
		web = WebClient.builder()
			.exchangeFunction(req -> Mono.<ClientResponse>never()
				.doOnSubscribe(s -> subscribed.set(true))
				.doOnCancel(() -> cancelled.set(true)));
		var response = model(journal(directory)).stream("question");
		var subscription = response.subscribe();
		assertTrue(subscribed.get());
		subscription.dispose();
		assertTrue(cancelled.get());
		assertEquals(1, events("MODEL_ATTEMPT_CANCELLED").size());
		assertEquals(1, events("MODEL_CALL_CANCELLED").size());
	}

	@Test
	void streamingToolRoundExecutesAndDeliversOnReactiveWorker() throws IOException {
		var calls = new java.util.concurrent.atomic.AtomicInteger();
		web = WebClient.builder().exchangeFunction(req -> {
			String frames = switch (calls.incrementAndGet()) {
				case 1 ->
					"""
							data: {"id":"a","model":"test","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"x","type":"function","function":{"name":"lookup","arguments":"{\\"code\\":\\"x\\"}"}}]}}]}

							data: {"id":"a","model":"test","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}],"usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}

							data: [DONE]

							""";
				case 2 ->
					"""
							data: {"id":"b","model":"test","choices":[{"index":0,"delta":{"role":"assistant","content":"ok"}}]}

							data: {"id":"b","model":"test","choices":[{"index":0,"delta":{},"finish_reason":"stop"}],"usage":{"prompt_tokens":3,"completion_tokens":1,"total_tokens":4}}

							data: [DONE]

							""";
				default -> throw new AssertionError("unexpected extra round");
			};
			return Mono.just(ClientResponse.create(HttpStatus.OK)
				.header(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
				.body(frames)
				.build());
		});
		var outputs = ChatClient.create(model(journal(directory)))
			.prompt()
			.user("question")
			.tools(new Lookup())
			.stream()
			.content()
			.subscribeOn(reactor.core.scheduler.Schedulers.parallel())
			.collectList()
			.block(java.time.Duration.ofSeconds(10));
		assertEquals("ok", String.join("", outputs));
		assertEquals(2, calls.get());
		assertEquals(2, events("MODEL_CALL_COMPLETED").size());
		assertEquals(1, events("TOOL_EXECUTION_COMPLETED").size());
		assertEquals(1, events("TOOL_RESULT_DELIVERY_COMPLETED").size());
	}

	@Test
	void overlappingStreamingRoundsBeforeDoneHaveDistinctParents() throws IOException {
		// 模型输出工具提议与网络流完成之间可能还有使用量帧。
		var session = new InteractionSession(journal(directory), Context.root(), Map.of());
		var one = session.begin("STREAM", Map.of());
		one.chunk("""
				{"id":"a","choices":[{"index":0,"delta":{"tool_calls":[
				{"index":0,"id":"t","function":{"name":"lookup","arguments":"{}"}}]}}]}
				""");
		one.chunk("""
				{"id":"a","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}
				""");
		var proposal = session.tools.find("t", "lookup");
		assertNotNull(proposal);
		proposal.invoke("{}", () -> "ready");
		var two = session.begin("STREAM",
				Map.of("messages", List.of(Map.of("role", "tool", "tool_call_id", "t", "content", "ready"))));
		two.chunk("""
				{"id":"b","choices":[{"index":0,"delta":{"content":"ok"},"finish_reason":"stop"}]}
				""");
		two.finish("m", null, null, Status.COMPLETED, null, true);
		one.finish("m", null, null, Status.COMPLETED, null, true);
		session.close(Status.COMPLETED, null);
		var attempts = events("MODEL_ATTEMPT_STARTED");
		assertEquals(2, events("MODEL_CALL_COMPLETED").size());
		assertNotEquals(attempts.get(0).interaction().modelCallId(), attempts.get(1).interaction().modelCallId());
		assertEquals(1, events("TOOL_CALL_PROPOSED").size());
		assertEquals(attempts.get(1).interaction().modelCallId(),
				events("TOOL_RESULT_DELIVERY_COMPLETED").get(0).interaction().receiverCallId());
	}

	@Test
	void localFactoryFailureIsNotAProviderFailure() throws IOException {
		var failure = new IllegalArgumentException("synthetic refusal");
		rest.requestFactory((uri, method) -> {
			throw failure;
		});
		var session = new InteractionSession(journal(directory), Context.root(), Map.of());
		try (var scope = session.attach(Context.root()).makeCurrent()) {
			assertSame(failure, assertThrows(IllegalArgumentException.class, () -> api()
				.embeddings(new org.springframework.ai.openai.api.OpenAiApi.EmbeddingRequest<>(List.of("q"), "emb"))));
		}
		session.close(Status.FAILED, failure);
		assertTrue(events("MODEL_ATTEMPT_FAILED").isEmpty());
		assertEquals("local_preparation", events("MODEL_ATTEMPT_REJECTED").get(0).interaction().outcome());
	}

	@Test
	void journalStorageFailureDoesNotChangeModelResponse() throws IOException {
		var path = java.nio.file.Files.createFile(directory.resolve("occupied"));
		answer(null);
		assertEquals("finished", model(journal(path)).call("query"));
		server.verify();
		assertEquals(0, java.nio.file.Files.size(path));
	}

}
