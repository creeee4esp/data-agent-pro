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

import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties.UsageMode;
import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.service.langfuse.ModelCallSource;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeUsageSummary;
import com.alibaba.cloud.ai.dataagent.service.schemalink.SchemaToolTrace;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;

import com.fasterxml.jackson.databind.JsonNode;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.model.ApiKey;
import org.springframework.ai.model.ModelOptionsUtils;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.core.codec.CodecException;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.UnsupportedMediaTypeException;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.support.ClientResponseWrapper;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.publisher.Sinks;

@Slf4j
final class UsageObservedOpenAiApi extends OpenAiApi {

	private static final String OBSERVATION = "langfuse.observation.";

	private static final String METADATA = OBSERVATION + "metadata.";

	private static final String SUCCESS = "success";

	private static final String ERROR = "error";

	private static final String CANCELLED = "cancelled";

	private static final String SSE_DONE = "[DONE]";

	private static final ThreadLocal<Attempt> SYNC_ATTEMPT = new ThreadLocal<>();

	private static final Object STREAM_ATTEMPT = new Object();

	private final Tracer tracer;

	private final StreamUsageContract streamUsageContract;

	private final ObservationMode mode;

	UsageObservedOpenAiApi(String baseUrl, ApiKey apiKey, MultiValueMap<String, String> headers, String completionsPath,
			String embeddingsPath, RestClient.Builder restClientBuilder, WebClient.Builder webClientBuilder,
			ResponseErrorHandler responseErrorHandler, Tracer tracer, StreamUsageContract streamUsageContract) {
		this(baseUrl, apiKey, headers, completionsPath, embeddingsPath, restClientBuilder, webClientBuilder,
				responseErrorHandler, tracer, streamUsageContract, ObservationMode.NATIVE);
	}

	UsageObservedOpenAiApi(String baseUrl, ApiKey apiKey, MultiValueMap<String, String> headers, String completionsPath,
			String embeddingsPath, RestClient.Builder restClientBuilder, WebClient.Builder webClientBuilder,
			ResponseErrorHandler responseErrorHandler, Tracer tracer, StreamUsageContract streamUsageContract,
			ObservationMode mode) {
		super(baseUrl, apiKey, headers, completionsPath, embeddingsPath, observeRestExchange(restClientBuilder),
				observeWebExchange(webClientBuilder), responseErrorHandler);
		this.tracer = tracer;
		this.streamUsageContract = Objects.requireNonNull(streamUsageContract, "streamUsageContract");
		this.mode = mode;
	}

	@Override
	public ResponseEntity<ChatCompletion> chatCompletionEntity(ChatCompletionRequest request,
			MultiValueMap<String, String> additionalHttpHeaders) {
		return observeResponse(Operation.CHAT, request == null ? null : request.model(),
				() -> super.chatCompletionEntity(request, additionalHttpHeaders), ChatCompletion::model,
				ChatCompletion::usage, request);
	}

	@Override
	public Flux<ChatCompletionChunk> chatCompletionStream(ChatCompletionRequest request,
			MultiValueMap<String, String> additionalHttpHeaders) {
		// 首次由父类立即校验。后续订阅重建父类的工具解析窗口，同时复用原有请求头。
		var first = new AtomicReference<>(super.chatCompletionStream(request, additionalHttpHeaders));
		MultiValueMap<String, String> headers = new LinkedMultiValueMap<>(additionalHttpHeaders).deepCopy();
		String requestedModel = request.model();
		return Flux.defer(() -> {
			Flux<ChatCompletionChunk> response = first.getAndSet(null);
			if (response == null) {
				response = super.chatCompletionStream(request, headers);
			}
			Attempt attempt = new Attempt(Operation.STREAM);
			attempt.chatRequest = request;
			Context enclosing = Context.current();
			AtomicReference<ChatCompletionChunk> last = new AtomicReference<>();
			return response.doOnNext(last::set).doOnComplete(() -> {
				ChatCompletionChunk chunk = last.get();
				attempt.finish(modelName(requestedModel, chunk == null ? null : chunk.model()), null, SUCCESS);
			}).doOnError(error -> attempt.finish(requestedModel, null, ERROR, error)).doFinally(signal -> {
				if (signal == SignalType.CANCEL) {
					// Spring AI 的 windowUntil 在首帧前可能仍持有上游，直接通知本次 HTTP 交换停止。
					attempt.cancelled.tryEmitEmpty();
					attempt.finish(requestedModel, null, CANCELLED);
				}
			}).contextWrite(context -> {
				var exchangeContext = context.put(STREAM_ATTEMPT, attempt);
				if ((InteractionSession.from(enclosing) != null
						|| ModelCallSource.from(enclosing) != ModelCallSource.UNKNOWN)
						&& !context.hasKey(NodeTracingLifecycleListener.REACTOR_CONTEXT_KEY)) {
					return exchangeContext.put(NodeTracingLifecycleListener.REACTOR_CONTEXT_KEY, enclosing);
				}
				return exchangeContext;
			});
		});
	}

	@Override
	public <T> ResponseEntity<EmbeddingList<Embedding>> embeddings(EmbeddingRequest<T> request) {
		return observeResponse(Operation.EMBEDDING, request == null ? null : request.model(),
				() -> super.embeddings(request), EmbeddingList::model, EmbeddingList::usage, null);
	}

	private <T> ResponseEntity<T> observeResponse(Operation operation, String requestedModel,
			Supplier<ResponseEntity<T>> request, Function<T, String> model, Function<T, Usage> usage,
			ChatCompletionRequest chatRequest) {
		Attempt attempt = new Attempt(operation);
		attempt.chatRequest = chatRequest;
		Attempt previous = SYNC_ATTEMPT.get();
		SYNC_ATTEMPT.set(attempt);
		ResponseEntity<T> response;
		try {
			response = request.get();
		}
		catch (RuntimeException ex) {
			attempt.finish(requestedModel, null, ERROR, ex);
			throw ex;
		}
		finally {
			if (previous == null) {
				SYNC_ATTEMPT.remove();
			}
			else {
				SYNC_ATTEMPT.set(previous);
			}
		}
		T body = response.getBody();
		// 只有 2xx 表示本次推理完成。保留自定义错误处理器选择返回的响应。
		boolean success = response.getStatusCode().is2xxSuccessful();
		if (success && body instanceof ChatCompletion chat) {
			attempt.chatResponse = chat;
		}
		attempt.finish(modelName(requestedModel, body == null ? null : model.apply(body)),
				success && body != null ? usage.apply(body) : null, success ? SUCCESS : ERROR);
		return response;
	}

	private static RestClient.Builder observeRestExchange(RestClient.Builder builder) {
		return builder.clone().requestInterceptor((request, body, execution) -> {
			Attempt attempt = SYNC_ATTEMPT.get();
			if (attempt == null) {
				return execution.execute(request, body);
			}
			attempt.begin(Context.current(), body);
			try {
				var response = execution.execute(request, body);
				return attempt.exchange == null ? response : attempt.exchange.tap(response);
			}
			catch (IllegalArgumentException ex) {
				// 底层工厂仍可拒绝本地请求参数。I/O 异常保留传输计量。
				attempt.discardPreparation(ex);
				throw ex;
			}
		});
	}

	private static WebClient.Builder observeWebExchange(WebClient.Builder builder) {
		return builder.clone().filter((request, next) -> Mono.deferContextual(context -> {
			Attempt attempt = context.getOrDefault(STREAM_ATTEMPT, null);
			if (attempt == null) {
				return next.exchange(request);
			}
			attempt.begin(context.getOrDefault(NodeTracingLifecycleListener.REACTOR_CONTEXT_KEY, Context.current()),
					attempt.chatRequest);
			ClientRequest observedRequest = ClientRequest.from(request)
				.body((output, bodyContext) -> Mono.defer(() -> request.body().insert(output, bodyContext))
					.doOnError(error -> {
						if (error instanceof CodecException || error instanceof UnsupportedMediaTypeException) {
							attempt.discardPreparation(error);
						}
					}))
				.build();
			var cancelled = attempt.cancelled.asMono();
			return next.exchange(observedRequest).takeUntilOther(cancelled).map(response -> {
				if (attempt.exchange != null)
					attempt.exchange.response(response.statusCode().value(), response.headers().asHttpHeaders());
				return new ClientResponseWrapper(response) {
					@Override
					public <T> Flux<T> bodyToFlux(Class<? extends T> elementClass) {
						Flux<T> body = super.<T>bodyToFlux(elementClass).takeUntilOther(cancelled);
						// 从父类即将读取的 SSE 事件中取证，保留解码结果与工具分片合并行为。
						return (attempt.exchange != null || attempt.contract != StreamUsageContract.UNVERIFIED)
								&& String.class.equals(elementClass)
										? body.doOnNext(data -> attempt.onSseData((String) data)) : body;
					}
				};
			});
		}));
	}

	private Span start(Operation operation, Instant startedAt, Context parent) {
		try {
			ModelCallSource source = ModelCallSource.from(parent);
			boolean unattributed = mode == ObservationMode.NATIVE && source == ModelCallSource.UNKNOWN;
			Context modelParent = unattributed && NodeTracingLifecycleListener.nodeIdentity(parent) != null
					? Context.root() : source.modelParent(parent);
			var builder = this.tracer.spanBuilder(operation.spanName)
				.setSpanKind(SpanKind.CLIENT)
				.setParent(modelParent)
				.setAttribute(METADATA + "call_source", unattributed ? "unattributed" : source.value())
				.setAttribute(LangfuseService.USAGE_VERSION,
						mode == ObservationMode.NATIVE ? UsageMode.MODEL.version : UsageMode.LEGACY.version)
				.setStartTimestamp(startedAt);
			String trigger = ModelCallSource.triggerTraceId(parent);
			if (trigger != null) {
				builder.setAttribute(METADATA + "trigger_trace_id", trigger);
			}
			var node = NodeTracingLifecycleListener.nodeIdentity(modelParent);
			if (node != null) {
				builder.setAttribute(METADATA + "agent_node", node.nodeId())
					.setAttribute(METADATA + "node_attempt", Integer.toString(node.attempt()));
			}
			return builder.startSpan();
		}
		catch (RuntimeException ex) {
			log.warn("Could not start model usage observation ({})", ex.getClass().getSimpleName());
			return null;
		}
	}

	private void finish(Span span, Operation operation, String model, Usage usage, String status, NodeUsageSummary summary) {
		try {
			try {
				boolean shadow = this.mode == ObservationMode.SHADOW;
				span.setAttribute(OBSERVATION + "type", shadow ? "span" : operation.observationType);
				if (StringUtils.hasText(model)) {
					span.setAttribute(shadow ? METADATA + "model_name" : OBSERVATION + "model.name", model);
				}
				span.setAttribute(METADATA + "model_type", operation == Operation.EMBEDDING ? "embedding" : "chat");
				if (this.streamUsageContract.provider != null) {
					span.setAttribute(METADATA + "provider", this.streamUsageContract.provider);
				}
				if (!shadow) {
					// 当前项目没有可验证的供应商价格版本，不把未知费用写成零。
					span.setAttribute(METADATA + "cost_status", "incomplete");
				}
				span.setAttribute(METADATA + "request_status", status);
				recordUsage(span, operation, usage, shadow, summary);
				if (ERROR.equals(status)) {
					span.setStatus(StatusCode.ERROR);
				}
				else if (SUCCESS.equals(status)) {
					span.setStatus(StatusCode.OK);
				}
			}
			finally {
				span.end();
			}
		}
		catch (RuntimeException ex) {
			log.warn("Could not finish model usage observation ({})", ex.getClass().getSimpleName());
		}
	}

	static String usageStatus(Usage usage, boolean embedding) {
		if (usage == null || !nonNegativeOrMissing(usage.promptTokens())
				|| !nonNegativeOrMissing(usage.completionTokens()) || !nonNegativeOrMissing(usage.totalTokens())
				|| (usage.promptTokens() == null && usage.completionTokens() == null && usage.totalTokens() == null))
			return "unavailable";
		return usage.promptTokens() != null && usage.totalTokens() != null
				&& (embedding || usage.completionTokens() != null) ? "provider_reported" : "partial";
	}

	private static void recordUsage(Span span, Operation operation, Usage usage, boolean shadow,
			NodeUsageSummary summary) {
		Integer input = usage == null ? null : usage.promptTokens();
		Integer output = usage == null ? null : usage.completionTokens();
		Integer total = usage == null ? null : usage.totalTokens();
		String usageStatus = usageStatus(usage, operation == Operation.EMBEDDING);
		if (!"unavailable".equals(usageStatus)) {
			if (shadow) {
				setTokenCount(span, "input_tokens", input);
				// 缓存输入是总输入的子集，仅供逐请求计算折扣。
				if (input != null && usage.promptTokensDetails() != null) {
					Integer cached = usage.promptTokensDetails().cachedTokens();
					if (cached != null && cached >= 0 && cached <= input) {
						setTokenCount(span, "cached_input_tokens", cached);
					}
				}
				setTokenCount(span, "output_tokens", output);
				setTokenCount(span, "total_tokens", total);
			}
			else {
				StringJoiner details = new StringJoiner(",", "{", "}");
				if (input != null) {
					details.add("\"input\":" + input);
				}
				if (output != null) {
					details.add("\"output\":" + output);
				}
				if (total != null) {
					details.add("\"total\":" + total);
				}
				span.setAttribute(OBSERVATION + "usage_details", details.toString());
			}
			span.setAttribute(METADATA + "usage_source", "provider");
		}
		span.setAttribute(METADATA + "usage_status", usageStatus);
		if (summary != null) {
			summary.record(usageStatus, input, output, total);
		}
	}

	private static void setTokenCount(Span span, String field, Integer count) {
		if (count != null) {
			span.setAttribute(METADATA + field, count.toString());
		}
	}

	private static boolean nonNegativeOrMissing(Integer count) {
		return count == null || count >= 0;
	}

	private static boolean validRawCount(JsonNode count) {
		// 字段缺失可以是部分 Usage。显式 null 和非整数值都不是真实计数。
		return count == null || (count.isIntegralNumber() && count.canConvertToInt() && count.intValue() >= 0);
	}

	private static String modelName(String requested, String returned) {
		return StringUtils.hasText(returned) ? returned : requested;
	}

	private final class Attempt {

		private final Operation operation;

		private final Sinks.Empty<Void> cancelled;

		private final StreamUsageContract contract;

		private Instant startedAt;

		private Context parent;

		private NodeUsageSummary summary;

		private ChatCompletionRequest chatRequest;

		private ChatCompletion chatResponse;

		private boolean finished;

		private ModelExchange exchange;

		private String lastSseEvent;

		private boolean sawDone;

		private Attempt(Operation operation) {
			this.operation = operation;
			this.cancelled = operation == Operation.STREAM ? Sinks.empty() : null;
			this.contract = operation == Operation.STREAM ? streamUsageContract : StreamUsageContract.UNVERIFIED;
		}

		// 先保存交换时的时间与父上下文，确认非本地准备失败后才创建 Span。
		private synchronized void begin(Context parentContext, Object request) {
			if (!this.finished && this.startedAt == null) {
				this.startedAt = Instant.now();
				this.parent = parentContext;
				var session = InteractionSession.from(parentContext);
				if (session != null)
					exchange = session.begin(operation.name(), request);
				ModelCallSource source = ModelCallSource.from(parentContext);
				if (mode == ObservationMode.NATIVE
						&& (source == ModelCallSource.AGENT_RUNTIME || source == ModelCallSource.EMBEDDING_RUNTIME)) {
					var node = NodeTracingLifecycleListener.nodeIdentity(parentContext);
					if (node != null && node.usage() != null) {
						this.summary = node.usage();
						this.summary.begin(operation == Operation.EMBEDDING);
					}
				}
			}
		}

		private synchronized void discardPreparation(Throwable failure) {
			if (!finished && summary != null) {
				summary.discardPreparation(operation == Operation.EMBEDDING);
				summary = null;
			}
			if (exchange != null)
				exchange.reject(failure);
			this.startedAt = null;
			this.parent = null;
		}

		private void finish(String model, Usage usage, String status) {
			finish(model, usage, status, null);
		}

		private void finish(String model, Usage usage, String status, Throwable failure) {
			Instant timestamp;
			Context parentContext;
			synchronized (this) {
				if (this.finished) {
					return;
				}
				this.finished = true;
				timestamp = this.startedAt;
				parentContext = this.parent;
			}
			if (timestamp != null) {
				Span span = tracer == null ? null : start(this.operation, timestamp, parentContext);
				Usage recorded = this.operation == Operation.STREAM && SUCCESS.equals(status) ? streamUsage() : usage;
				if (exchange != null) {
					Status state = SUCCESS.equals(status) ? Status.COMPLETED
							: CANCELLED.equals(status) ? Status.CANCELLED : RunJournal.failure(failure);
					exchange.finish(model, recorded, spanId(span), state, failure, sawDone);
				}
				if (span != null) {
					if (operation == Operation.CHAT && chatRequest != null) {
						SchemaToolTrace.onChat(parentContext, tracer, span, chatRequest, chatResponse);
					}

					UsageObservedOpenAiApi.this.finish(span, this.operation, model, recorded, status, summary);
				}
			}
		}

		private String spanId(Span span) {
			if (span == null)
				return null;
			try {
				var ctx = span.getSpanContext();
				return ctx.isValid() ? ctx.getSpanId() : null;
			}
			catch (RuntimeException failure) {
				log.warn("Model span identity unavailable ({})", failure.getClass().getSimpleName());
				return null;
			}
		}

		private void onSseData(String data) {
			if (SSE_DONE.equals(data)) {
				this.sawDone = true;
			}
			else if (!this.sawDone) {
				this.lastSseEvent = data;
				if (exchange != null)
					exchange.chunk(data);
			}
		}

		private Usage streamUsage() {
			if (this.lastSseEvent == null || (this.contract == StreamUsageContract.DEEPSEEK && !this.sawDone)) {
				return null;
			}
			try {
				// 在转换成 Integer 前校验 SSE 末帧的原始类型，避免截断或其他宽松转换。
				JsonNode event = ModelOptionsUtils.jsonToObject(this.lastSseEvent, JsonNode.class);
				JsonNode usage = event.path("usage");
				if (!usage.isObject() || !validRawCount(usage.get("prompt_tokens"))
						|| !validRawCount(usage.get("completion_tokens")) || !validRawCount(usage.get("total_tokens"))) {
					return null;
				}
				return this.contract.finalUsage(ModelOptionsUtils.OBJECT_MAPPER.convertValue(event, ChatCompletionChunk.class));
			}
			catch (RuntimeException ex) {
				log.warn("Could not read final streaming usage ({})", ex.getClass().getSimpleName());
				return null;
			}
		}

	}

	enum StreamUsageContract {

		OPENAI("openai"), DEEPSEEK("deepseek"), UNVERIFIED(null);

		private final String provider;

		StreamUsageContract(String provider) {
			this.provider = provider;
		}

		private Usage finalUsage(ChatCompletionChunk chunk) {
			if (chunk == null || chunk.usage() == null || chunk.choices() == null) {
				return null;
			}
			List<ChatCompletionChunk.ChunkChoice> choices = chunk.choices();
			// 只认已知协议的末帧，避免把前面的累计值误当作完整请求用量。
			return switch (this) {
				case OPENAI -> choices.isEmpty() ? chunk.usage() : null;
				case DEEPSEEK -> choices.size() == 1 && isDeepSeekFinish(choices.get(0)) ? chunk.usage() : null;
				case UNVERIFIED -> null;
			};
		}

		private static boolean isDeepSeekFinish(ChatCompletionChunk.ChunkChoice choice) {
			if (choice == null || choice.finishReason() == null) {
				return false;
			}
			ChatCompletionMessage delta = choice.delta();
			return delta == null || ((delta.rawContent() == null || "".equals(delta.rawContent()))
					&& (delta.reasoningContent() == null || delta.reasoningContent().isEmpty())
					&& (delta.toolCalls() == null || delta.toolCalls().isEmpty()));
		}

	}

	enum ObservationMode {

		NATIVE, SHADOW

	}

	private enum Operation {

		CHAT("model.chat", "generation"), STREAM("model.chat.stream", "generation"),
		EMBEDDING("model.embedding", "embedding");

		private final String spanName;

		private final String observationType;

		Operation(String spanName, String observationType) {
			this.spanName = spanName;
			this.observationType = observationType;
		}

	}

}
