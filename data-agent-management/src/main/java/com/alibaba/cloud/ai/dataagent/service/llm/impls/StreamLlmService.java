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
package com.alibaba.cloud.ai.dataagent.service.llm.impls;

import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.AiModelRegistry;
import com.alibaba.cloud.ai.dataagent.service.langfuse.LlmTracingAdvisor;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmCallContext;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import io.opentelemetry.context.Context;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.StructuredOutputValidationAdvisor;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.openai.OpenAiChatOptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 每个方法在被调用的那一刻记下当前的 OTel 上下文（通常是所在节点的 span），通过 advisor 参数交给
 * {@link LlmTracingAdvisor}。真正的模型请求会在别的线程上执行，那时 {@link Context#current()} 已经不是这个节点了。
 * <p>
 * 同一个上下文里还带着节点 id（{@link LlmCallContext}）：节点在 {@code thinkingDisabledNodes} 里时，本次请求关闭推理。
 */
public class StreamLlmService implements LlmService {

	private final AiModelRegistry registry;

	private final Set<String> thinkingDisabledNodes;

	public StreamLlmService(AiModelRegistry registry) {
		this(registry, Collections.emptyList());
	}

	public StreamLlmService(AiModelRegistry registry, List<String> thinkingDisabledNodes) {
		this.registry = registry;
		this.thinkingDisabledNodes = new HashSet<>(thinkingDisabledNodes);
	}

	@Override
	public Flux<ChatResponse> call(String system, String user) {
		return prompt(Context.current()).system(system).user(user).stream().chatResponse();
	}

	@Override
	public Flux<ChatResponse> call(String system, String user, Class<?> outputType) {
		Context parent = Context.current();
		return Mono.fromCallable(
				() -> prompt(parent).system(system).user(user).advisors(validation(outputType)).call().chatResponse())
			.subscribeOn(Schedulers.boundedElastic())
			.flux();
	}

	@Override
	public Flux<ChatResponse> callSystem(String system) {
		return prompt(Context.current()).system(system).stream().chatResponse();
	}

	@Override
	public Flux<ChatResponse> callUser(String user) {
		return prompt(Context.current()).user(user).stream().chatResponse();
	}

	@Override
	public Flux<ChatResponse> callUser(String user, Class<?> outputType) {
		Context parent = Context.current();
		return Mono.fromCallable(() -> prompt(parent).user(user).advisors(validation(outputType)).call().chatResponse())
			.subscribeOn(Schedulers.boundedElastic())
			.flux();
	}

	/**
	 * 每次调用的公共部分：把调用方的上下文作为 advisor 参数传给 LlmTracingAdvisor（generation span 的父级）；
	 * 所在节点配置了关闭推理时，加上对应的请求参数。
	 */
	private ChatClient.ChatClientRequestSpec prompt(Context parent) {
		ChatClient.ChatClientRequestSpec spec = registry.getChatClient()
			.prompt()
			.advisors(a -> a.param(LlmTracingAdvisor.PARENT_CONTEXT, parent));
		if (thinkingDisabledNodes.contains(LlmCallContext.nodeId(parent))) {
			// 只设置 extraBody；模型名、温度等其余参数由模型的默认参数补齐
			spec.options(OpenAiChatOptions.builder().extraBody(Map.of("thinking", Map.of("type", "disabled"))).build());
		}
		return spec;
	}

	private static StructuredOutputValidationAdvisor validation(Class<?> outputType) {
		return StructuredOutputValidationAdvisor.builder().outputType(outputType).maxRepeatAttempts(2).build();
	}

}
