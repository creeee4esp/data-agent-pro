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

/** 让跨包的评测测试使用真实采集器和 MockRestServiceServer，无需放宽生产类的可见性。 */
public final class BenchmarkMockApi {

	private BenchmarkMockApi() {
	}

	public static OpenAiApi create(RestClient.Builder rest, Tracer tracer) {
		return new UsageObservedOpenAiApi("https://mock.invalid", new SimpleApiKey("fixture"), new HttpHeaders(),
				"/v1/chat/completions", "/v1/embeddings", rest, WebClient.builder(),
				RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER, tracer,
				UsageObservedOpenAiApi.StreamUsageContract.UNVERIFIED, UsageObservedOpenAiApi.ObservationMode.SHADOW);
	}

}
