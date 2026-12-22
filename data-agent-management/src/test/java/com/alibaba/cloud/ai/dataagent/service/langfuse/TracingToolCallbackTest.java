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
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * {@link TracingToolCallback}：每次工具调用一个 tool span，记录参数、结果和错误，并挂在当前 span（llm）下面。
 */
class TracingToolCallbackTest {

	private static final AttributeKey<String> TYPE = AttributeKey.stringKey("langfuse.observation.type");

	private static final AttributeKey<String> INPUT = AttributeKey.stringKey("input.value");

	private static final AttributeKey<String> OUTPUT = AttributeKey.stringKey("output.value");

	private final RecordingExporter exporter = new RecordingExporter();

	private SdkTracerProvider tracerProvider;

	private Tracer tracer;

	@BeforeEach
	void setUp() {
		tracerProvider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
		tracer = tracerProvider.get("test");
	}

	@AfterEach
	void tearDown() {
		tracerProvider.close();
	}

	@Test
	void call_recordsToolNameInputOutputUnderCurrentSpan() {
		ToolCallback tool = new TracingToolCallback(fake("explore_schema", input -> "rows: 3"), tracer);

		Span llm = tracer.spanBuilder("llm").startSpan();
		String result;
		try (Scope ignored = llm.makeCurrent()) {
			result = tool.call("{\"sql\":\"SELECT 1\"}");
		}
		llm.end();

		assertEquals("rows: 3", result);
		SpanData span = only("explore_schema");
		assertEquals("tool", span.getAttributes().get(TYPE));
		assertEquals("{\"sql\":\"SELECT 1\"}", span.getAttributes().get(INPUT));
		assertEquals("rows: 3", span.getAttributes().get(OUTPUT));
		assertEquals(llm.getSpanContext().getSpanId(), span.getParentSpanId());
	}

	@Test
	void callWithToolContext_isTracedAndDelegated() {
		List<ToolContext> seen = new ArrayList<>();
		ToolCallback delegate = new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return DefaultToolDefinition.builder().name("ctx_tool").description("d").inputSchema("{}").build();
			}

			@Override
			public String call(String toolInput) {
				return "no-context";
			}

			@Override
			public String call(String toolInput, ToolContext toolContext) {
				seen.add(toolContext);
				return "with-context";
			}
		};
		ToolContext context = new ToolContext(Map.of("k", "v"));

		assertEquals("with-context", new TracingToolCallback(delegate, tracer).call("{}", context));
		assertSame(context, seen.get(0));
		assertEquals("with-context", only("ctx_tool").getAttributes().get(OUTPUT));
	}

	@Test
	void failure_marksSpanAsErrorAndRethrows() {
		ToolCallback tool = new TracingToolCallback(fake("broken", input -> {
			throw new IllegalStateException("database unavailable");
		}), tracer);

		assertThrows(IllegalStateException.class, () -> tool.call("{}"));

		SpanData span = only("broken");
		assertEquals(StatusCode.ERROR, span.getStatus().getStatusCode());
		assertTrue(span.getStatus().getDescription().contains("database unavailable"));
		assertEquals(1, span.getEvents().size(), "exception should be recorded as a span event");
	}

	@Test
	void longResult_isTruncated() {
		String big = "x".repeat(TracingToolCallback.MAX_ATTRIBUTE_CHARS + 100);
		new TracingToolCallback(fake("big", input -> big), tracer).call("{}");

		String output = only("big").getAttributes().get(OUTPUT);
		assertTrue(output.startsWith("x".repeat(TracingToolCallback.MAX_ATTRIBUTE_CHARS)));
		assertTrue(output.endsWith("chars total)"));
	}

	@Test
	void wrap_withoutTracer_returnsSameList() {
		List<ToolCallback> callbacks = List.of(fake("a", input -> ""));
		assertSame(callbacks, TracingToolCallback.wrap(callbacks, null));
		assertEquals(TracingToolCallback.class, TracingToolCallback.wrap(callbacks, tracer).get(0).getClass());
	}

	/** 和 schema 补全一样走真实的 Spring AI 工具循环：tool span 挂在 LlmTracingAdvisor 建的 llm 下面。 */
	@Test
	void realToolLoop_toolSpanNestsUnderLlmGeneration() {
		RestClient.Builder rest = RestClient.builder();
		MockRestServiceServer server = MockRestServiceServer.bindTo(rest).build();
		String base = "https://synthetic.invalid";
		server.expect(requestTo(base + "/v1/chat/completions"))
			.andRespond(withSuccess(
					"""
							{"id":"r1","model":"m","choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant",
							"tool_calls":[{"id":"t1","type":"function","function":{"name":"lookup","arguments":"{\\"code\\":\\"A\\"}"}}]}}],
							"usage":{"prompt_tokens":10,"completion_tokens":3,"total_tokens":13}}
							""",
					MediaType.APPLICATION_JSON));
		server.expect(requestTo(base + "/v1/chat/completions")).andRespond(withSuccess("""
				{"id":"r2","model":"m","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant",
				"content":"done"}}],"usage":{"prompt_tokens":20,"completion_tokens":2,"total_tokens":22}}
				""", MediaType.APPLICATION_JSON));
		OpenAiApi api = OpenAiApi.builder().baseUrl(base).apiKey("synthetic-only").restClientBuilder(rest).build();
		OpenAiChatModel model = OpenAiChatModel.builder()
			.openAiApi(api)
			.defaultOptions(OpenAiChatOptions.builder().model("m").build())
			.build();
		ChatClient client = ChatClient.builder(model).defaultAdvisors(new LlmTracingAdvisor(tracer)).build();

		String answer = client.prompt()
			.user("q")
			.toolCallbacks(TracingToolCallback.wrap(List.of(ToolCallbacks.from(new Lookup())), tracer))
			.call()
			.content();

		assertEquals("done", answer);
		server.verify();
		SpanData llm = only("llm");
		SpanData tool = only("lookup");
		assertEquals(llm.getSpanId(), tool.getParentSpanId());
		assertEquals("{\"code\":\"A\"}", tool.getAttributes().get(INPUT));
		assertEquals("\"label-A\"", tool.getAttributes().get(OUTPUT));
	}

	static final class Lookup {

		@Tool(description = "return a synthetic label")
		public String lookup(String code) {
			return "label-" + code;
		}

	}

	private static ToolCallback fake(String name, java.util.function.Function<String, String> body) {
		return new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return DefaultToolDefinition.builder().name(name).description("d").inputSchema("{}").build();
			}

			@Override
			public String call(String toolInput) {
				return body.apply(toolInput);
			}
		};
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
