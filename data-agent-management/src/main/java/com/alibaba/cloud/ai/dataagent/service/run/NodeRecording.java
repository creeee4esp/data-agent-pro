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
package com.alibaba.cloud.ai.dataagent.service.run;

import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal.Execution;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal.Execution.Visit;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** 在真实 action 边界保留写集。每次执行持有自己的 Visit，不按节点名查找正在执行的实例。 */
public final class NodeRecording {

	private NodeRecording() {
	}

	public static Map<String, Object> apply(Execution execution, String id, NodeAction action, OverAllState state)
			throws Exception {
		if (execution == null) {
			return action.apply(state);
		}
		String name = action.getClass().getSimpleName();
		if (name.isEmpty() || action.getClass().isSynthetic()) {
			name = id;
		}
		var visit = execution.enter(id, name, state.data());
		if (visit == null) {
			return action.apply(state);
		}
		Context parent = Context.current();
		try (Scope ignored = visit.context(parent).makeCurrent()) {
			Map<String, Object> result = action.apply(state);
			// 与 Graph 1.1.2.2 的首个 Flux / Mono 选择一致，不额外订阅。
			var entry = result.entrySet()
				.stream()
				.filter(e -> e.getValue() instanceof Flux<?>)
				.findFirst()
				.or(() -> result.entrySet().stream().filter(e -> e.getValue() instanceof Mono<?>).findFirst());
			if (entry.isEmpty()) {
				visit.end(Status.COMPLETED, null, result);
				return result;
			}
			var output = new LinkedHashMap<>(result);
			String key = entry.get().getKey();
			Object publisher = output.remove(key);
			Flux<?> source = publisher instanceof Mono<?> mono ? mono.flux() : (Flux<?>) publisher;
			var deferred = observe(source, execution, visit, parent, id, name, state, output);
			var wrapped = new LinkedHashMap<>(result);
			wrapped.put(key, publisher instanceof Mono<?> ? deferred.singleOrEmpty() : deferred);
			return wrapped;
		}
		catch (Exception error) {
			visit.end(RunJournal.failure(error), error, null);
			throw error;
		}
	}

	private static <T> Flux<T> observe(Flux<T> source, Execution execution, Visit first, Context parent, String id,
			String name, OverAllState state, Map<String, Object> immediate) {
		var subscribed = new AtomicBoolean();
		return Flux.defer(() -> {
			Visit visit = subscribed.getAndSet(true) ? execution.enter(id, name, state.data()) : first;
			if (visit == null) {
				return source;
			}
			var outcome = new Outcome(immediate);
			Object key = NodeTracingLifecycleListener.REACTOR_CONTEXT_KEY;
			return source.doOnNext(outcome::accept)
				.doOnComplete(() -> outcome.finish(visit, false))
				.doOnError(error -> visit.end(RunJournal.failure(error), error, null))
				.doOnCancel(() -> outcome.finish(visit, true))
				.contextWrite(view -> view.put(key, visit.context(view.getOrDefault(key, parent))));
		});
	}

	private static final class Outcome {

		private final Map<String, Object> immediate;

		private volatile Throwable error;

		private volatile Object result;

		private volatile boolean done;

		Outcome(Map<String, Object> immediate) {
			this.immediate = immediate;
		}

		void accept(Object value) {
			if (value instanceof GraphResponse<?> response) {
				var output = response.getOutput();
				if (output != null && output.isCompletedExceptionally()) {
					error = output.handle((ignored, cause) -> cause).getNow(null);
				}
				else if (response.isDone()) {
					result = response.resultValue().orElse(null);
					done = true;
				}
			}
		}

		void finish(Visit visit, boolean cancelled) {
			if (error != null) {
				visit.end(RunJournal.failure(error), error, null);
			}
			else if (!done) {
				visit.end(cancelled ? Status.CANCELLED : Status.INTERRUPTED, null, null);
			}
			else {
				// 立即返回的更新和流末尾的更新可能包含同名键，分别保留。
				Object delta = immediate.isEmpty() ? result
						: Map.of("immediate", immediate, "deferred", result == null ? Map.of() : result);
				visit.end(Status.COMPLETED, null, delta);
			}
		}

	}

}
