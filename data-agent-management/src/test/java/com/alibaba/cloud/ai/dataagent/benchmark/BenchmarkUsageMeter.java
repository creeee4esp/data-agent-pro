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

import com.alibaba.cloud.ai.dataagent.config.OpenTelemetryConfig;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.DynamicModelFactory;
import com.alibaba.cloud.ai.dataagent.service.schemalink.index.EmbeddingCacheStore;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.springframework.retry.support.RetrySynchronizationManager;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** 每个实验独占一个 SDK。初始化与逐题串行收口，同步 onEnd 保留 Spring Retry 上下文。 */
final class BenchmarkUsageMeter implements SpanProcessor {

	private static final String META = "langfuse.observation.metadata.";

	private final SdkTracerProvider sdk = SdkTracerProvider.builder().addSpanProcessor(this).build();

	private final List<Attempt> attempts = new ArrayList<>();

	private final List<Tool> tools = new ArrayList<>();

	private String completion;

	record Attempt(String id, String type, String model, String status, String usage, Long input, Long output,
			Long total, Long cachedInput, long nanos, int retry) {
	}

	record Tool(String name, String status, String modelCallId, Long round, Long executionNs, String delivery,
			boolean executed) {
	}

	record Batch(List<Attempt> attempts, int toolExecutions, List<Tool> tools, String completion) {

		Batch(List<Attempt> attempts, int toolExecutions) {
			this(attempts, toolExecutions, List.of(), null);
		}
	}

	io.opentelemetry.api.trace.Tracer tracer() {
		return sdk.get("benchmark.p4");
	}

	DynamicModelFactory factory(DataAgentProperties properties) {
		properties.getModelObservability().setEnabled(true);
		properties.getModelObservability().setSchemaToolsEnabled(true);
		// 只用配置对象的 SHADOW 模式选择逻辑，不调用 openTelemetry()，不会创建网络 exporter。
		return new DynamicModelFactory(properties, new OpenTelemetryConfig(), tracer());
	}

	@Override
	public void onStart(Context parent, ReadWriteSpan span) {
	}

	@Override
	public boolean isStartRequired() {
		return false;
	}

	@Override
	public boolean isEndRequired() {
		return true;
	}

	@Override
	public synchronized void onEnd(ReadableSpan ended) {
		SpanData span = ended.toSpanData();
		if ("schema.tool".equals(span.getName())) {
			var attrs = span.getAttributes();
			boolean executed = Boolean.TRUE.equals(attrs.get(AttributeKey.booleanKey(META + "executed")));
			tools.add(new Tool(field(span, "tool_name"), field(span, "tool_status"), field(span, "model_call_id"),
					attrs.get(AttributeKey.longKey(META + "model_round")),
					attrs.get(AttributeKey.longKey(META + "execution_ns")), field(span, "result_delivery"), executed));
		}
		if ("schema.completion".equals(span.getName())) {
			completion = field(span, "completion_status");
		}
		if ("model.chat".equals(span.getName()) || "model.embedding".equals(span.getName())) {
			var context = RetrySynchronizationManager.getContext();
			attempts.add(new Attempt(span.getSpanId(), field(span, "model_type"), field(span, "model_name"),
					field(span, "request_status"), field(span, "usage_status"), number(span, "input_tokens"),
					number(span, "output_tokens"), number(span, "total_tokens"), number(span, "cached_input_tokens"),
					span.getEndEpochNanos() - span.getStartEpochNanos(),
					context == null ? 0 : context.getRetryCount()));
		}
	}

	private static String field(SpanData span, String key) {
		return span.getAttributes().get(AttributeKey.stringKey(META + key));
	}

	private static Long number(SpanData span, String key) {
		String value = field(span, key);
		return value == null ? null : Long.valueOf(value);
	}

	synchronized String completionStatus() {
		return completion;
	}

	synchronized void requireDrained() {
		if (!attempts.isEmpty() || !tools.isEmpty() || completion != null) {
			throw new IllegalStateException("Separate indexing from question usage before starting");
		}
	}

	synchronized Batch drain() {
		var batch = new Batch(List.copyOf(attempts), Math.toIntExact(tools.stream().filter(Tool::executed).count()),
				List.copyOf(tools), completion);
		attempts.clear();
		tools.clear();
		completion = null;
		return batch;
	}

	void shutdownMeter() {
		sdk.close();
	}

	// 正式配对禁用跨题、跨模型缓存，但保留 CachingEmbeddingModel 单批内原有去重语义。
	static final EmbeddingCacheStore NO_CACHE = new EmbeddingCacheStore() {
		@Override
		public Map<String, float[]> getAll(Collection<String> keys) {
			return Map.of();
		}

		@Override
		public void putAll(Map<String, float[]> vectors) {
		}
	};

}
