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
package com.alibaba.cloud.ai.dataagent.service.graph;

import com.alibaba.cloud.ai.dataagent.config.DataAgentConfiguration;
import com.alibaba.cloud.ai.dataagent.config.OpenTelemetryConfig;
import com.alibaba.cloud.ai.dataagent.controller.GraphController;
import com.alibaba.cloud.ai.dataagent.properties.CodeExecutorProperties;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.AiModelRegistry;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.SynchronousObservedApi;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.MultiTurnContextManager;
import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.llm.impls.StreamLlmService;
import com.alibaba.cloud.ai.dataagent.service.run.FileRunStore;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore;
import com.alibaba.cloud.ai.dataagent.util.NodeBeanUtil;
import com.alibaba.cloud.ai.dataagent.workflow.node.IntentRecognitionNode;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RunGraphIT {

	@Test
	void syntheticGreetingThroughMainGraph(@TempDir Path dir) throws Exception {
		var rest = RestClient.builder();
		var server = MockRestServiceServer.bindTo(rest).build();
		server.expect(request -> assertEquals("/chat/completions", request.getURI().getPath()))
			.andRespond(withSuccess(
					"""
							{"model":"deepseek-flash","choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant",
							"content":"{\\"classification\\":\\"《闲聊或无关指令》\\",\\"response\\":\\"你好\\"}"}}],
							"usage":{"prompt_tokens":20,"completion_tokens":10,"total_tokens":30}}
							""",
					MediaType.APPLICATION_JSON));
		greeting(dir, rest, "fixture");
		server.verify();
	}

	// 生产主图真实分派，只有意图识别节点可执行业务。隔离会话、其他节点、检查点和 OTel。
	static void greeting(Path dir, RestClient.Builder rest, String key) throws Exception {
		var worker = Executors.newSingleThreadExecutor();
		try (var sdk = SdkTracerProvider.builder().build()) {
			var tracer = sdk.get("isolated");
			var transport = new AtomicReference<RunJournal.Identity>();
			var trace = new AtomicReference<String>();
			rest.requestInterceptor((request, body, execution) -> {
				transport.set(RunJournal.identity(Context.current()));
				trace.set(Span.current().getSpanContext().getTraceId());
				return execution.execute(request, body);
			});
			var options = OpenAiChatOptions.builder().model("deepseek-flash").maxTokens(128).temperature(0.0).build();
			options.setExtraBody(Map.of("thinking", Map.of("type", "disabled")));
			var model = OpenAiChatModel.builder()
				.openAiApi(SynchronousObservedApi.create(rest, tracer, key))
				.defaultOptions(options)
				.retryTemplate(RetryTemplate.builder().maxAttempts(1).build())
				.build();
			var registry = mock(AiModelRegistry.class);
			when(registry.getChatClient()).thenReturn(ChatClient.create(model));
			var intent = new IntentRecognitionNode(new StreamLlmService(registry));
			var properties = new DataAgentProperties();
			properties.getModelObservability().setEnabled(true);
			var telemetry = new OpenTelemetryConfig();
			telemetry.setEnabled(true);
			var langfuse = new LangfuseService(tracer, telemetry, properties);
			var listener = new NodeTracingLifecycleListener(tracer, langfuse, properties, telemetry);
			var journal = new RunJournal(new FileRunStore(dir));
			listener.configureJournal(journal);
			var app = mock(ApplicationContext.class, invocation -> {
				Class<?> type = invocation.getArgument(0);
				if (type == NodeTracingLifecycleListener.class) {
					return listener;
				}
				return type == IntentRecognitionNode.class ? intent : mock(type);
			});
			var setup = new DataAgentConfiguration();
			var graph = setup.nl2sqlGraph(new NodeBeanUtil(app), new CodeExecutorProperties());
			var memory = MemorySaver.builder().build();
			var turns = mock(MultiTurnContextManager.class);
			when(turns.buildContext(anyString())).thenReturn("(无)");
			var service = new GraphServiceImpl(graph, setup.nl2sqlGraphCompileConfig(memory, listener), memory, worker,
					turns, langfuse, listener);
			service.configureJournal(journal);
			var replies = new GraphController(service)
				.streamSearch("1", "synthetic", null, "你好，请简单打个招呼。", false, null, false, false,
						new MockServerHttpResponse())
				.collectList()
				.block(Duration.ofSeconds(65));
			assertTrue(replies.stream().anyMatch(event -> "complete".equals(event.event())));
			var reopened = new FileRunStore(dir);
			assertEquals(1, reopened.runs().size());
			var history = reopened.read(reopened.runs().get(0));
			assertEquals(List.of(), history.issues());
			assertEquals(6, history.events().size());
			var node = history.events().get(4);
			assertEquals(RunStore.Status.COMPLETED, node.status());
			assertEquals(RunStore.Status.COMPLETED, history.events().get(5).status());
			assertEquals("IntentRecognitionNode", node.node().nodeName());
			assertEquals(node.runId(), transport.get().runId());
			assertEquals(node.executionId(), transport.get().executionId());
			assertEquals(node.node(), transport.get().node());
			assertEquals(node.traceId(), trace.get());
			assertEquals(RunStore.Capture.COMPLETE, node.output().status());
			assertEquals(RunStore.Capture.COMPLETE, history.events().get(5).output().status());
		}
		finally {
			worker.shutdownNow();
		}
	}

}
