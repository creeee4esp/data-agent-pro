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

import java.net.URI;

import com.alibaba.cloud.ai.dataagent.config.OpenTelemetryConfig;
import com.alibaba.cloud.ai.dataagent.dto.ModelConfigDTO;
import com.alibaba.cloud.ai.dataagent.enums.ModelType;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties.UsageMode;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.UsageObservedOpenAiApi.ObservationMode;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.UsageObservedOpenAiApi.StreamUsageContract;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal;
import io.opentelemetry.api.trace.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.HttpHost;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.model.SimpleApiKey;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.retry.RetryUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.transport.ProxyProvider;

@Slf4j
@Service
public class DynamicModelFactory {

	// Spring AI 1.1.2 的 Builder 未公开默认路径，子类构造时需显式传入。
	private static final String DEFAULT_COMPLETIONS_PATH = "/v1/chat/completions";

	private static final String DEFAULT_EMBEDDINGS_PATH = "/v1/embeddings";

	private final Tracer usageTracer;

	private final ObservationMode observationMode;

	private final RunJournal journal;

	public DynamicModelFactory() {
		this.journal = null;
		this.usageTracer = null;
		this.observationMode = ObservationMode.SHADOW;
	}

	public DynamicModelFactory(DataAgentProperties properties, OpenTelemetryConfig telemetryConfig,
			@Qualifier("langfuseTracer") Tracer langfuseTracer) {
		this(properties, telemetryConfig, langfuseTracer, new RunJournal(properties));
	}

	@Autowired
	public DynamicModelFactory(DataAgentProperties properties, OpenTelemetryConfig telemetryConfig,
			@Qualifier("langfuseTracer") Tracer langfuseTracer, RunJournal journal) {
		this.journal = journal.interactionsEnabled() ? journal : null;
		this.observationMode = telemetryConfig.usageMode(properties) == UsageMode.MODEL ? ObservationMode.NATIVE
				: ObservationMode.SHADOW;
		this.usageTracer = properties.getModelObservability().isEnabled() && telemetryConfig.isEnabled()
				? langfuseTracer : null;
	}

	/**
	 * 统一使用 OpenAiChatModel，通过 baseUrl 实现多厂商兼容
	 */
	public ChatModel createChatModel(ModelConfigDTO config) {

		log.info("Creating NEW ChatModel instance. Provider: {}, Model: {}, BaseUrl: {}", config.getProvider(),
				config.getModelName(), config.getBaseUrl());
		// 1. 验证参数
		checkBasic(config);

		// 2. 构建 OpenAiApi (核心通讯对象)
		OpenAiApi openAiApi = createApi(config, ModelType.CHAT);

		// 3. 构建运行时选项 (设置默认的模型名称，如 "deepseek-chat" 或 "gpt-4")
		OpenAiChatOptions openAiChatOptions = OpenAiChatOptions.builder()
			.model(config.getModelName())
			.temperature(config.getTemperature())
			.maxTokens(config.getMaxTokens())
			.streamUsage(true)
			.build();
		// 4. 返回统一的 OpenAiChatModel
		var builder = OpenAiChatModel.builder().openAiApi(openAiApi).defaultOptions(openAiChatOptions);
		if (journal == null)
			return builder.build();
		return InteractionSession.chat(journal, java.util.Objects.toString(config.getProvider(), "unavailable"),
				builder.toolCallingManager(JournalTools.manager()).build());
	}

	/**
	 * Embedding 同理
	 */
	public EmbeddingModel createEmbeddingModel(ModelConfigDTO config) {
		log.info("Creating NEW EmbeddingModel instance. Provider: {}, Model: {}, BaseUrl: {}", config.getProvider(),
				config.getModelName(), config.getBaseUrl());
		checkBasic(config);

		OpenAiApi openAiApi = createApi(config, ModelType.EMBEDDING);
		var model = new OpenAiEmbeddingModel(openAiApi, MetadataMode.EMBED,
				OpenAiEmbeddingOptions.builder().model(config.getModelName()).build(),
				RetryUtils.DEFAULT_RETRY_TEMPLATE);
		return journal == null ? model : InteractionSession.embedding(journal,
				java.util.Objects.toString(config.getProvider(), "unavailable"), config.getModelName(), model);
	}

	private OpenAiApi createApi(ModelConfigDTO config, ModelType type) {
		boolean chat = type == ModelType.CHAT;
		String completionsPath = chat ? config.getCompletionsPath() : null;
		String embeddingsPath = chat ? null : config.getEmbeddingsPath();
		String apiKey = StringUtils.hasText(config.getApiKey()) ? config.getApiKey() : "";
		String baseUrl = config.getBaseUrl();
		RestClient.Builder restClient = getProxiedRestClientBuilder(config);
		WebClient.Builder webClient = getProxiedWebClientBuilder(config);
		if (this.usageTracer != null || journal != null) {
			String chatPath = StringUtils.hasText(completionsPath) ? completionsPath : DEFAULT_COMPLETIONS_PATH;
			String embeddingPath = StringUtils.hasText(embeddingsPath) ? embeddingsPath : DEFAULT_EMBEDDINGS_PATH;
			return new UsageObservedOpenAiApi(baseUrl, new SimpleApiKey(apiKey), new LinkedMultiValueMap<>(), chatPath,
					embeddingPath, restClient, webClient, RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER, this.usageTracer,
					verifiedContract(config.getProvider(), baseUrl, chat ? chatPath : embeddingPath, type),
					this.observationMode);
		}

		OpenAiApi.Builder apiBuilder = OpenAiApi.builder()
			.apiKey(apiKey)
			.baseUrl(baseUrl)
			.restClientBuilder(restClient)
			.webClientBuilder(webClient);

		if (StringUtils.hasText(completionsPath)) {
			apiBuilder.completionsPath(completionsPath);
		}
		if (StringUtils.hasText(embeddingsPath)) {
			apiBuilder.embeddingsPath(embeddingsPath);
		}
		return apiBuilder.build();
	}

	private static StreamUsageContract verifiedContract(String provider, String baseUrl, String requestPath,
			ModelType type) {
		URI endpoint;
		try {
			endpoint = URI.create(baseUrl);
		}
		catch (IllegalArgumentException ex) {
			// 分类不承担 URL 校验，原有 URI 模板仍交由 Spring 客户端处理。
			return StreamUsageContract.UNVERIFIED;
		}
		if (!"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getRawUserInfo() != null
				|| endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
				|| (endpoint.getPort() != -1 && endpoint.getPort() != 443) || endpoint.getRawPath() == null) {
			return StreamUsageContract.UNVERIFIED;
		}
		String basePath = endpoint.getRawPath();
		String path = (basePath.endsWith("/") ? basePath.substring(0, basePath.length() - 1) : basePath) + requestPath;
		boolean chat = type == ModelType.CHAT;
		if ("openai".equalsIgnoreCase(provider) && "api.openai.com".equalsIgnoreCase(endpoint.getHost())
				&& (chat ? DEFAULT_COMPLETIONS_PATH : DEFAULT_EMBEDDINGS_PATH).equals(path)) {
			return StreamUsageContract.OPENAI;
		}
		if (chat && "deepseek".equalsIgnoreCase(provider) && "api.deepseek.com".equalsIgnoreCase(endpoint.getHost())
				&& (DEFAULT_COMPLETIONS_PATH.equals(path) || "/chat/completions".equals(path))) {
			return StreamUsageContract.DEEPSEEK;
		}
		return StreamUsageContract.UNVERIFIED;
	}

	private static void checkBasic(ModelConfigDTO config) {
		Assert.hasText(config.getBaseUrl(), "baseUrl must not be empty");
		if (!"custom".equalsIgnoreCase(config.getProvider())) {
			Assert.hasText(config.getApiKey(), "apiKey must not be empty");
		}
		Assert.hasText(config.getModelName(), "modelName must not be empty");
	}

	private RestClient.Builder getProxiedRestClientBuilder(ModelConfigDTO config) {
		if (config.getProxyEnabled() == null || !config.getProxyEnabled()) {
			// 显式使用 JDK HttpClient：默认选中的 Apache HttpClient 5 读取 DeepSeek 等接口的非流式响应时，
			// 响应体会在第一个字符后被截断（JSON parse error: Unexpected
			// end-of-input），流式调用（WebClient）不受影响
			// 读取超时与代理路径（Netty responseTimeout）一致：服务端繁忙时请求可能挂住约 10 分钟，超时后失败并由 Spring AI 重试
			JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory();
			requestFactory.setReadTimeout(java.time.Duration.ofMinutes(3));
			return RestClient.builder().requestFactory(requestFactory);
		}

		// 打印同步代理日志
		log.info("【Proxy-Init】Model [{}] is using SYNC proxy -> {}:{}", config.getModelName(), config.getProxyHost(),
				config.getProxyPort());

		BasicCredentialsProvider credsProvider = new BasicCredentialsProvider();
		if (StringUtils.hasText(config.getProxyUsername())) {
			log.info("【Proxy-Auth】Enabling Basic Auth for SYNC proxy, user: {}", config.getProxyUsername());
			credsProvider.setCredentials(new AuthScope(config.getProxyHost(), config.getProxyPort()),
					new UsernamePasswordCredentials(config.getProxyUsername(),
							config.getProxyPassword().toCharArray()));
		}

		CloseableHttpClient httpClient = HttpClients.custom()
			.setProxy(new HttpHost(config.getProxyHost(), config.getProxyPort()))
			.setDefaultCredentialsProvider(credsProvider)
			.build();

		return RestClient.builder().requestFactory(new HttpComponentsClientHttpRequestFactory(httpClient));
	}

	private WebClient.Builder getProxiedWebClientBuilder(ModelConfigDTO config) {
		if (config.getProxyEnabled() == null || !config.getProxyEnabled()) {
			return WebClient.builder();
		}

		log.info("【Proxy-Init】Model [{}] is using ASYNC (Netty) proxy -> {}:{}", config.getModelName(),
				config.getProxyHost(), config.getProxyPort());

		HttpClient nettyClient = HttpClient.create().responseTimeout(java.time.Duration.ofMinutes(3)).proxy(p -> {
			ProxyProvider.Builder proxyBuilder = p.type(ProxyProvider.Proxy.HTTP)
				.host(config.getProxyHost())
				.port(config.getProxyPort());

			if (StringUtils.hasText(config.getProxyUsername())) {
				log.info("【Proxy-Auth】Enabling Basic Auth for ASYNC proxy, user: {}", config.getProxyUsername());
				proxyBuilder.username(config.getProxyUsername()).password(s -> config.getProxyPassword());
			}
		});

		return WebClient.builder().clientConnector(new ReactorClientHttpConnector(nettyClient));
	}

}
