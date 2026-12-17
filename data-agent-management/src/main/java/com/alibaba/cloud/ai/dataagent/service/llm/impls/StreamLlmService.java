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
import com.alibaba.cloud.ai.dataagent.service.langfuse.ModelCallSource;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import lombok.AllArgsConstructor;
import org.springframework.ai.chat.client.advisor.StructuredOutputValidationAdvisor;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.Callable;

@AllArgsConstructor
public class StreamLlmService implements LlmService {

	private final AiModelRegistry registry;

	@Override
	public Flux<ChatResponse> call(String system, String user) {
		return registry.getChatClient().prompt().system(system).user(user).stream().chatResponse();
	}

	@Override
	public Flux<ChatResponse> call(String system, String user, Class<?> outputType) {
		StructuredOutputValidationAdvisor advisor = StructuredOutputValidationAdvisor.builder()
			.outputType(outputType)
			.maxRepeatAttempts(2)
			.build();
		return structuredCall(() -> registry.getChatClient()
			.prompt()
			.system(system)
			.user(user)
			.advisors(advisor)
			.call()
			.chatResponse());
	}

	@Override
	public Flux<ChatResponse> callSystem(String system) {
		return registry.getChatClient().prompt().system(system).stream().chatResponse();
	}

	@Override
	public Flux<ChatResponse> callUser(String user) {
		return registry.getChatClient().prompt().user(user).stream().chatResponse();
	}

	@Override
	public Flux<ChatResponse> callUser(String user, Class<?> outputType) {
		StructuredOutputValidationAdvisor advisor = StructuredOutputValidationAdvisor.builder()
			.outputType(outputType)
			.maxRepeatAttempts(2)
			.build();
		return structuredCall(
				() -> registry.getChatClient().prompt().user(user).advisors(advisor).call().chatResponse());
	}

	private Flux<ChatResponse> structuredCall(Callable<ChatResponse> call) {
		// 同步节点在自己的 Scope 内直接 block 时，没有外层 Publisher 可写入 Reactor Context。
		Context assemblyContext = NodeTracingLifecycleListener.currentNodeContext();
		// 无根图也能明确用途；不能为它构造节点或沿用已结束的父 Span。
		ModelCallSource source = ModelCallSource.from(Context.current());
		Context sourceOnly = source == ModelCallSource.UNKNOWN ? null : source.attach(Context.root());
		return Mono.deferContextual(view -> {
			Context fallback = assemblyContext != null && Span.fromContext(assemblyContext).isRecording()
					? assemblyContext : sourceOnly;
			Context parent = view.getOrDefault(NodeTracingLifecycleListener.REACTOR_CONTEXT_KEY, fallback);
			if (parent == null) {
				return Mono.fromCallable(call);
			}
			return Mono.fromCallable(() -> {
				try (Scope ignored = parent.makeCurrent()) {
					return call.call();
				}
			});
		}).subscribeOn(Schedulers.boundedElastic()).flux();
	}

}
