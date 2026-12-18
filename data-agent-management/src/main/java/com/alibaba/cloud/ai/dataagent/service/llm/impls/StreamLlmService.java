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
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import io.opentelemetry.context.Context;
import lombok.AllArgsConstructor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.StructuredOutputValidationAdvisor;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.function.Consumer;

/**
 * 每个方法在被调用的那一刻记下当前的 OTel 上下文（通常是所在节点的 span），通过 advisor 参数交给
 * {@link LlmTracingAdvisor}。真正的模型请求会在别的线程上执行，那时 {@link Context#current()} 已经不是这个节点了。
 */
@AllArgsConstructor
public class StreamLlmService implements LlmService {

	private final AiModelRegistry registry;

	@Override
	public Flux<ChatResponse> call(String system, String user) {
		return registry.getChatClient()
			.prompt()
			.system(system)
			.user(user)
			.advisors(traceParent(Context.current()))
			.stream()
			.chatResponse();
	}

	@Override
	public Flux<ChatResponse> call(String system, String user, Class<?> outputType) {
		StructuredOutputValidationAdvisor advisor = StructuredOutputValidationAdvisor.builder()
			.outputType(outputType)
			.maxRepeatAttempts(2)
			.build();
		Context parent = Context.current();
		return Mono
			.fromCallable(() -> registry.getChatClient()
				.prompt()
				.system(system)
				.user(user)
				.advisors(advisor)
				.advisors(traceParent(parent))
				.call()
				.chatResponse())
			.subscribeOn(Schedulers.boundedElastic())
			.flux();
	}

	@Override
	public Flux<ChatResponse> callSystem(String system) {
		return registry.getChatClient()
			.prompt()
			.system(system)
			.advisors(traceParent(Context.current()))
			.stream()
			.chatResponse();
	}

	@Override
	public Flux<ChatResponse> callUser(String user) {
		return registry.getChatClient()
			.prompt()
			.user(user)
			.advisors(traceParent(Context.current()))
			.stream()
			.chatResponse();
	}

	@Override
	public Flux<ChatResponse> callUser(String user, Class<?> outputType) {
		StructuredOutputValidationAdvisor advisor = StructuredOutputValidationAdvisor.builder()
			.outputType(outputType)
			.maxRepeatAttempts(2)
			.build();
		Context parent = Context.current();
		return Mono
			.fromCallable(() -> registry.getChatClient()
				.prompt()
				.user(user)
				.advisors(advisor)
				.advisors(traceParent(parent))
				.call()
				.chatResponse())
			.subscribeOn(Schedulers.boundedElastic())
			.flux();
	}

	/**
	 * 把调用方的上下文作为advisor参数传下去，LlmTracingAdvisor用它作为generation span的父级
	 */
	private static Consumer<ChatClient.AdvisorSpec> traceParent(Context parent) {
		return spec -> spec.param(LlmTracingAdvisor.PARENT_CONTEXT, parent);
	}

}
