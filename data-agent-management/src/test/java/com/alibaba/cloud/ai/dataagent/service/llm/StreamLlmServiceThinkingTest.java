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
package com.alibaba.cloud.ai.dataagent.service.llm;

import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.AiModelRegistry;
import com.alibaba.cloud.ai.dataagent.service.llm.impls.StreamLlmService;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * 按节点关闭推理：节点 id 在配置里时，请求体带上 thinking=disabled，且模型名、温度等默认参数不丢。
 */
class StreamLlmServiceThinkingTest {

	private static final String BASE = "https://synthetic.invalid";

	private static final String NODE = "FEASIBILITY_ASSESSMENT_NODE";

	/** 结构化输出用的类型，校验通过即可。 */
	public static class Out {

		public String content;

	}

	private static String reply() {
		return """
				{"id":"r","model":"deepseek-flash","choices":[{"index":0,"finish_reason":"stop",
				"message":{"role":"assistant","content":"{\\"content\\":\\"ok\\"}"}}],
				"usage":{"prompt_tokens":10,"completion_tokens":2,"total_tokens":12}}
				""";
	}

	/** 用真实的 OpenAiChatModel 发请求，在 HTTP 层检查请求体。 */
	private StreamLlmService serviceOverHttp(MockRestServiceServer[] server) {
		RestClient.Builder rest = RestClient.builder();
		server[0] = MockRestServiceServer.bindTo(rest).build();
		OpenAiApi api = OpenAiApi.builder().baseUrl(BASE).apiKey("synthetic-only").restClientBuilder(rest).build();
		OpenAiChatModel model = OpenAiChatModel.builder()
			.openAiApi(api)
			.defaultOptions(OpenAiChatOptions.builder().model("deepseek-flash").temperature(0.0).maxTokens(100).build())
			.build();
		AiModelRegistry registry = mock(AiModelRegistry.class);
		when(registry.getChatClient()).thenReturn(ChatClient.create(model));
		return new StreamLlmService(registry, List.of(NODE));
	}

	@Test
	void configuredNode_sendsThinkingDisabledAndKeepsDefaults() {
		MockRestServiceServer[] server = new MockRestServiceServer[1];
		StreamLlmService service = serviceOverHttp(server);
		server[0].expect(requestTo(BASE + "/v1/chat/completions"))
			.andExpect(jsonPath("$.thinking.type").value("disabled"))
			.andExpect(jsonPath("$.model").value("deepseek-flash"))
			.andExpect(jsonPath("$.temperature").value(0.0))
			.andExpect(jsonPath("$.max_tokens").value(100))
			.andRespond(withSuccess(reply(), MediaType.APPLICATION_JSON));

		try (Scope ignored = LlmCallContext.withNode(Context.current(), NODE).makeCurrent()) {
			service.callUser("q", Out.class).blockLast();
		}
		server[0].verify();
	}

	@Test
	void otherNode_doesNotSendThinking() {
		MockRestServiceServer[] server = new MockRestServiceServer[1];
		StreamLlmService service = serviceOverHttp(server);
		server[0].expect(requestTo(BASE + "/v1/chat/completions"))
			.andExpect(jsonPath("$.thinking").doesNotExist())
			.andExpect(jsonPath("$.model").value("deepseek-flash"))
			.andRespond(withSuccess(reply(), MediaType.APPLICATION_JSON));

		try (Scope ignored = LlmCallContext.withNode(Context.current(), "SQL_GENERATE_NODE").makeCurrent()) {
			service.callUser("q", Out.class).blockLast();
		}
		server[0].verify();
	}

	@Test
	void outsideAnyNode_doesNotSendThinking() {
		MockRestServiceServer[] server = new MockRestServiceServer[1];
		StreamLlmService service = serviceOverHttp(server);
		server[0].expect(requestTo(BASE + "/v1/chat/completions"))
			.andExpect(jsonPath("$.thinking").doesNotExist())
			.andRespond(withSuccess(reply(), MediaType.APPLICATION_JSON));

		service.callUser("q", Out.class).blockLast();
		server[0].verify();
	}

	/** 流式调用走同一个 prompt()：在模型层检查收到的参数。 */
	@Test
	void streamingCall_carriesThinkingDisabledOption() {
		AtomicReference<ChatOptions> seen = new AtomicReference<>();
		ChatModel model = new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				throw new UnsupportedOperationException();
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				seen.set(prompt.getOptions());
				return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("x")))));
			}
		};
		AiModelRegistry registry = mock(AiModelRegistry.class);
		when(registry.getChatClient()).thenReturn(ChatClient.create(model));
		StreamLlmService service = new StreamLlmService(registry, List.of(NODE));

		Flux<ChatResponse> flux;
		try (Scope ignored = LlmCallContext.withNode(Context.current(), NODE).makeCurrent()) {
			flux = service.callUser("q");
		}
		flux.blockLast();

		assertEquals("disabled",
				((java.util.Map<?, ?>) ((OpenAiChatOptions) seen.get()).getExtraBody().get("thinking")).get("type"));
	}

	@Test
	void llmCallContext_withoutNode_returnsNull() {
		assertNull(LlmCallContext.nodeId(Context.root()));
		assertEquals(NODE, LlmCallContext.nodeId(LlmCallContext.withNode(Context.root(), NODE)));
	}

}
