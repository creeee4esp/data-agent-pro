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

import com.alibaba.cloud.ai.dataagent.service.langfuse.ModelCallSource;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Interaction;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.retry.support.RetrySynchronizationManager;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/** 一个顶层模型调用或流订阅拥有独立的工具历史。内部的 Spring AI 递归轮次共享历史。 */
final class InteractionSession {

	private static final ContextKey<InteractionSession> KEY = ContextKey.named("journal-conversation");

	final RunJournal.Recorder recorder;

	final JournalTools tools;

	final Map<String, Object> configuration;

	private Call pending;

	private final java.util.Set<ModelExchange> active = new java.util.LinkedHashSet<>();

	private boolean closed;

	private Status lastStatus;

	InteractionSession(RunJournal journal, Context context, Map<String, Object> config) {
		var source = ModelCallSource.from(context);
		this.recorder = journal.recorder(source.modelParent(context), source.value());
		this.configuration = new LinkedHashMap<>(config);
		configuration.put("source", source.value());
		configuration.put("trigger_trace_id", ModelCallSource.triggerTraceId(context));
		this.tools = new JournalTools(recorder);
	}

	static InteractionSession from(Context context) {
		return context.get(KEY);
	}

	Context attach(Context parent) {
		return parent.with(KEY, this);
	}

	static Map<String, Object> options(ChatOptions options) {
		Map<String, Object> data = new LinkedHashMap<>();
		if (options != null) {
			data.put("model", options.getModel());
			data.put("temperature", options.getTemperature());
			data.put("max_tokens", options.getMaxTokens());
			data.put("top_p", options.getTopP());
			data.put("frequency_penalty", options.getFrequencyPenalty());
			data.put("presence_penalty", options.getPresencePenalty());
			data.put("stop", options.getStopSequences());
		}
		return data;
	}

	static ChatModel chat(RunJournal journal, String provider, ChatModel delegate) {
		return new ChatModel() {
			@Override
			public ChatOptions getDefaultOptions() {
				return delegate.getDefaultOptions();
			}

			private InteractionSession session(Context context, Prompt prompt) {
				return new InteractionSession(journal, context,
						Map.of("provider", provider, "factory_defaults", options(getDefaultOptions()), "prompt_options",
								options(prompt.getOptions()), "option_origin", "framework_merged", "system_defaults",
								"unavailable"));
			}

			@Override
			public ChatResponse call(Prompt prompt) {
				if (prompt == null)
					return delegate.call(prompt);
				return session(Context.current(), prompt).invoke(() -> delegate.call(prompt));
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				var enclosing = Context.current();
				var result = delegate.stream(prompt);
				var key = NodeTracingLifecycleListener.REACTOR_CONTEXT_KEY;
				return Flux.deferContextual(view -> {
					Context parent = view.getOrDefault(key, enclosing);
					var session = session(parent, prompt);
					return result.doOnComplete(() -> session.close(Status.COMPLETED, null))
						.doOnError(error -> session.close(RunJournal.failure(error), error))
						.doFinally(signal -> {
							if (signal == reactor.core.publisher.SignalType.CANCEL)
								session.close(Status.CANCELLED, null);
						})
						.contextWrite(c -> c.put(key, session.attach(parent)));
				});
			}
		};
	}

	static EmbeddingModel embedding(RunJournal journal, String provider, String model, EmbeddingModel delegate) {
		return new EmbeddingModel() {
			private <T> T observe(Supplier<T> work) {
				return new InteractionSession(journal, Context.current(),
						Map.of("provider", provider, "factory_model", model))
					.invoke(work);
			}

			@Override
			public EmbeddingResponse call(EmbeddingRequest request) {
				return observe(() -> delegate.call(request));
			}

			@Override
			public float[] embed(Document document) {
				return observe(() -> delegate.embed(document));
			}

			@Override
			public int dimensions() {
				return observe(delegate::dimensions);
			}
		};
	}

	private <T> T invoke(Supplier<T> work) {
		try (var scope = attach(Context.current()).makeCurrent()) {
			T response = work.get();
			close(Status.COMPLETED, null);
			return response;
		}
		catch (RuntimeException | Error ex) {
			close(RunJournal.failure(ex), ex);
			throw ex;
		}
	}

	final class Call {

		final UUID id = UUID.randomUUID();

		final Instant time = Instant.now();

		final long clock = System.nanoTime();

		final Object retry;

		final UUID event;

		int attempts;

		Throwable error;

		Status result = Status.INTERRUPTED;

		Call(String kind) {
			retry = "STREAM".equals(kind) ? null : RetrySynchronizationManager.getContext();
			var info = new LinkedHashMap<>(configuration);
			info.put("call_type", kind);
			event = recorder.write("MODEL_CALL_STARTED", JournalTools.parent(recorder), detail(), Status.RUNNING, time,
					null, info, null, null);
		}

		private Interaction detail() {
			return new Interaction(2, id, null, attempts, null, null, null, null, null, null);
		}

		void end() {
			recorder.write("MODEL_CALL_" + result, event, detail(), result, time, System.nanoTime() - clock, null, null,
					error);
		}

	}

	synchronized ModelExchange begin(String kind, Object request) {
		if (closed)
			return null;
		var retry = RetrySynchronizationManager.getContext();
		if (pending != null && (retry == null || pending.retry != retry || retry.getRetryCount() == 0)) {
			pending.end();
			pending = null;
		}
		Call call = pending == null ? new Call(kind) : pending;
		pending = null;
		var exchange = new ModelExchange(this, call, kind, request);
		active.add(exchange);
		return exchange;
	}

	synchronized void finished(ModelExchange exchange, Call call, Status status, Throwable error) {
		active.remove(exchange);
		lastStatus = status;
		call.result = status;
		call.error = error;
		// 只有同步模板会重试，等模板下一次尝试或顶层退出时结算失败调用。
		if (status == Status.COMPLETED || call.retry == null) {
			call.end();
		}
		else {
			if (pending != null)
				pending.end();
			pending = call;
		}
	}

	synchronized void close(Status status, Throwable error) {
		if (closed)
			return;
		closed = true;
		for (var exchange : java.util.List.copyOf(active))
			exchange.finish(null, null, null, status == Status.COMPLETED ? Status.INTERRUPTED : status, error, false);
		if (pending != null)
			pending.end();
		recorder.close(status == Status.COMPLETED && lastStatus == Status.INTERRUPTED ? Status.INTERRUPTED : status,
				error);
	}

}
