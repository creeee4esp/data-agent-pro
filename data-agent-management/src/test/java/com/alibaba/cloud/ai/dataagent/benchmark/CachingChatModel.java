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
package com.alibaba.cloud.ai.dataagent.benchmark;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Getter;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

/**
 * 评测用的对话模型缓存。v2 将端点、模型、采样配置、工具定义和消息分开编码。模型对比正式比较绕开磁盘。
 * <p>
 * 工具调用的循环在被包装模型的一次 {@link #call} 内完成，所以一条缓存对应一次完整的补全；命中时工具不会再执行。 每条缓存是
 * {@code <cacheDir>/<sha256>.json}，内容为回答文本和（累计的）token 用量。
 */
class CachingChatModel implements ChatModel {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private final ChatModel delegate;

	private final String modelName;

	private final Path cacheDir;

	/** 只读缓存：未命中时直接报错，不调用模型（用来保证一次评测不花 token）。 */
	private final boolean cacheOnly;

	private final String namespace;

	@Getter
	private final boolean bypass;

	record CacheStats(long hits, long misses, long replayNanos, Long input, Long output) {
	}

	private CacheStats interval = new CacheStats(0, 0, 0, 0L, 0L);

	synchronized CacheStats drainCacheStats() {
		var result = interval;
		interval = new CacheStats(0, 0, 0, 0L, 0L);
		return result;
	}

	private static Long replay(Long sum, JsonNode field) {
		return sum != null && field.isIntegralNumber() && field.asLong() >= 0 ? sum + field.asLong() : null;
	}

	/** 调用次数 / 未命中次数。 */
	@Getter
	private long calls;

	@Getter
	private long misses;

	/** 兼容历史报告的等效用量，含缓存重放。 */
	@Getter
	private long promptTokens;

	@Getter
	private long completionTokens;

	private long cacheHits;

	private long replayInput;

	private long replayOutput;

	private Long knownFreshInput;

	private Long knownFreshOutput;

	synchronized BenchmarkRunInfo.ChatUsage usageSnapshot() {
		return new BenchmarkRunInfo.ChatUsage(cacheHits, replayInput, replayOutput, knownFreshInput, knownFreshOutput,
				"incomplete");
	}

	CachingChatModel(ChatModel delegate, String modelName, Path cacheDir) {
		this(delegate, modelName, cacheDir, false);
	}

	CachingChatModel(ChatModel delegate, String modelName, Path cacheDir, boolean cacheOnly) {
		this(delegate, modelName, cacheDir, cacheOnly, "local", false);
	}

	CachingChatModel(ChatModel delegate, String modelName, Path cacheDir, boolean cacheOnly, String namespace,
			boolean bypass) {
		if (cacheOnly && bypass) {
			throw new IllegalArgumentException("cache-only cannot bypass cache");
		}
		this.namespace = namespace;
		this.bypass = bypass;
		this.delegate = delegate;
		this.modelName = modelName;
		this.cacheDir = cacheDir;
		this.cacheOnly = cacheOnly;
	}

	@Override
	public synchronized ChatResponse call(Prompt prompt) {
		calls++;
		long start = System.nanoTime();
		Path file = bypass ? null : cacheDir.resolve(key(prompt) + ".json");
		try {
			String content;
			long in;
			long out;
			if (!bypass && Files.exists(file)) {
				JsonNode node = MAPPER.readTree(file.toFile());
				interval = new CacheStats(interval.hits + 1, interval.misses, interval.replayNanos + System.nanoTime() - start,
						replay(interval.input, node.path("promptTokens")), replay(interval.output, node.path("completionTokens")));
				content = node.path("content").asText();
				in = node.path("promptTokens").asLong();
				out = node.path("completionTokens").asLong();
				cacheHits++;
				replayInput += in;
				replayOutput += out;
			}
			else {
				misses++;
				interval = new CacheStats(interval.hits, interval.misses + 1, interval.replayNanos, interval.input, interval.output);
				if (cacheOnly) {
					throw new IllegalStateException("Chat cache miss in cache-only mode: " + file.getFileName());
				}
				ChatResponse response = delegate.call(prompt);
				content = response.getResult() == null ? "" : response.getResult().getOutput().getText();
				Usage usage = response.getMetadata() == null ? null : response.getMetadata().getUsage();
				// Spring AI 的 EmptyUsage 会返回零，不能把它当成供应商显式报告的零。
				if (usage != null && !(usage instanceof EmptyUsage)) {
					knownFreshInput = addKnown(knownFreshInput, usage.getPromptTokens());
					knownFreshOutput = addKnown(knownFreshOutput, usage.getCompletionTokens());
				}
				in = usage == null || usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
				out = usage == null || usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
				Map<String, Object> entry = new LinkedHashMap<>();
				entry.put("model", modelName);
				entry.put("content", content);
				boolean known = usage != null && !(usage instanceof EmptyUsage);
				entry.put("promptTokens", known ? usage.getPromptTokens() : null);
				entry.put("completionTokens", known ? usage.getCompletionTokens() : null);
				// 空回答不缓存：推理模型的思考用完 max_tokens 时 content 为空（finish_reason=length），下次应重新请求
				if (!bypass && content != null && !content.trim().isEmpty()) {
					Files.createDirectories(cacheDir);
					MAPPER.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), entry);
				}
			}
			promptTokens += in;
			completionTokens += out;
			return new ChatResponse(Collections.singletonList(new Generation(new AssistantMessage(content))));
		}
		catch (IOException e) {
			throw new UncheckedIOException("Cannot read or write chat cache " + file, e);
		}
	}

	private static Long addKnown(Long sum, Integer tokens) {
		if (tokens == null || tokens < 0) {
			return sum;
		}
		return sum == null ? tokens.longValue() : sum + tokens;
	}

	/**
	 * 流式调用也走缓存：内部调用 {@link #call}，把完整回答包成只有一个元素的 Flux。
	 * <p>
	 * 生产代码的 fineSelect、generateSql 走 stream()；评测只关心最终文本，不需要逐字输出。
	 */
	@Override
	public Flux<ChatResponse> stream(Prompt prompt) {
		return Flux.defer(() -> Flux.just(call(prompt)));
	}

	/** 必须透传：ChatClient 从这里复制选项，工具调用依赖它是 ToolCallingChatOptions。 */
	@Override
	public ChatOptions getDefaultOptions() {
		return delegate.getDefaultOptions();
	}

	private static List<Object> options(ChatOptions options) {
		List<Object> fields = new ArrayList<>();
		if (options != null) {
			fields.addAll(Arrays.asList(options.getModel(), options.getTemperature(), options.getMaxTokens(),
					options.getTopP(), options.getTopK(), options.getStopSequences(), options.getFrequencyPenalty(),
					options.getPresencePenalty()));
		}
		if (options instanceof ToolCallingChatOptions tools) {
			fields.add(tools.getInternalToolExecutionEnabled());
			fields.add(tools.getToolNames().stream().sorted().toList());
			for (var callback : tools.getToolCallbacks()) {
				var tool = callback.getToolDefinition();
				fields.add(Arrays.asList(tool.name(), tool.description(), tool.inputSchema(),
						callback.getToolMetadata().returnDirect()));
			}
		}
		return fields;
	}

	String key(Prompt prompt) {
		// 只序列化白名单字段，避免把 HTTP headers、密钥和 ToolContext 纳入身份。
		List<Object> parts = new ArrayList<>(List.of("v2", namespace, modelName, options(getDefaultOptions()),
				options(prompt.getOptions())));
		for (Message message : prompt.getInstructions()) {
			parts.add(Arrays.asList(message.getMessageType(), message.getText()));
		}
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(MAPPER.writeValueAsBytes(parts));
			StringBuilder hex = new StringBuilder();
			for (byte b : hash) {
				hex.append(String.format("%02x", b));
			}
			return hex.toString();
		}
		catch (NoSuchAlgorithmException | IOException e) {
			throw new IllegalStateException(e);
		}
	}

}
