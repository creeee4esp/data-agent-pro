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
package com.alibaba.cloud.ai.dataagent.service.aimodelconfig;

import io.opentelemetry.api.trace.Tracer;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;

/** 仅供测试源码给同步请求采集器传入带预算拦截的 HTTP 客户端。 */
public final class SynchronousObservedApi {

	private SynchronousObservedApi() {
	}

	public static OpenAiApi create(RestClient.Builder rest, Tracer tracer, String key) {
		return new UsageObservedOpenAiApi("https://api.deepseek.com", new SimpleApiKey(key), new HttpHeaders(),
				"/chat/completions", "/v1/embeddings", rest, WebClient.builder()
					.exchangeFunction(request -> reactor.core.publisher.Mono.error(
							new IllegalStateException("Schema ablation requires synchronous HTTP accounting"))),
				RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER, tracer, UsageObservedOpenAiApi.StreamUsageContract.DEEPSEEK,
				UsageObservedOpenAiApi.ObservationMode.SHADOW);
	}

}
