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

import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Interaction;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.fasterxml.jackson.databind.JsonNode;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.ModelOptionsUtils;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.model.tool.internal.ToolCallReactiveContextHolder;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** 复用框架的执行、转换与错误处理。工具名仅用于校验，不能用作调用身份。 */
public final class JournalTools {

	private static final ContextKey<Execution> CURRENT = ContextKey.named("journal-tool-execution");

	/** 仅观察注解工具的转换前值，返回值保持 Spring AI 默认转换结果。 */
	public static final class ResultConverter implements org.springframework.ai.tool.execution.ToolCallResultConverter {

		private final org.springframework.ai.tool.execution.DefaultToolCallResultConverter delegate = new org.springframework.ai.tool.execution.DefaultToolCallResultConverter();

		@Override
		public String convert(Object result, java.lang.reflect.Type type) {
			Execution current = Context.current().get(CURRENT);
			if (current != null)
				current.raw(result);
			return delegate.convert(result, type);
		}

	}

	private final RunJournal.Recorder recorder;

	private final List<Proposal> proposals = new java.util.concurrent.CopyOnWriteArrayList<>();

	JournalTools(RunJournal.Recorder recorder) {
		this.recorder = recorder;
	}

	static UUID parent(RunJournal.Recorder owner) {
		Execution execution = Context.current().get(CURRENT);
		return execution != null && execution.owner().executionId().equals(owner.owner().executionId())
				? execution.event : null;
	}

	public static void businessStarted(Object actual) {
		Execution execution = Context.current().get(CURRENT);
		if (execution != null)
			execution.business(actual);
	}

	public static void outcome(String status) {
		Execution execution = Context.current().get(CURRENT);
		if (execution != null)
			execution.outcome = status;
	}

	class Proposal {

		final UUID id = UUID.randomUUID();

		final UUID model;

		final UUID attempt;

		final String external;

		final String name;

		final String arguments;

		final UUID proposed;

		final AtomicInteger tries = new AtomicInteger();

		volatile Execution last;

		int historySize;

		Proposal(UUID model, UUID attempt, UUID parent, String external, String name, String arguments, int index,
				int choice) {
			this.model = model;
			this.attempt = attempt;
			this.external = external;
			this.name = name;
			this.arguments = arguments;
			Map<String, Object> info = new LinkedHashMap<>();
			info.put("provider_tool_call_id", external);
			info.put("tool_name", name);
			info.put("raw_arguments", arguments);
			info.put("call_index", index);
			info.put("choice", choice);
			proposed = recorder.write(model == null ? "TOOL_EXTERNAL_REQUEST" : "TOOL_CALL_PROPOSED", parent,
					detail(null, 0, null), Status.RUNNING, Instant.now(), null, info, null, null);
			try {
				JsonNode parsed = ModelOptionsUtils.jsonToObject(arguments, JsonNode.class);
				if (parsed == null || !parsed.isObject())
					throw new IllegalArgumentException("Expected arguments object");
				recorder.write("TOOL_ARGUMENTS_PARSED", proposed, detail(null, 0, null), Status.RUNNING, Instant.now(),
						null, null, parsed, null);
			}
			catch (RuntimeException error) {
				recorder.write("TOOL_ARGUMENTS_INVALID", proposed, detail(null, 0, "parse_error"), Status.FAILED,
						Instant.now(), null, null, null, error);
			}
		}

		Interaction detail(UUID execution, int no, String outcome) {
			return new Interaction(2, model, attempt, no, id, execution, null, null, null, outcome);
		}

		String invoke(String actual, Supplier<String> work) {
			var execution = new Execution(this, actual);
			try (var scope = Context.current().with(CURRENT, execution).makeCurrent()) {
				String result = work.get();
				execution.finish(result, null);
				return result;
			}
			catch (RuntimeException | Error error) {
				execution.finish(null, error);
				throw error;
			}
		}

	}

	private final class Execution {

		final Proposal proposal;

		final UUID id = UUID.randomUUID();

		final Instant time = Instant.now();

		final long clock = System.nanoTime();

		final int number;

		final UUID event;

		String outcome;

		String result;

		Execution(Proposal proposal, String input) {
			this.proposal = proposal;
			number = proposal.tries.incrementAndGet();
			event = recorder.write("TOOL_EXECUTION_STARTED", proposal.proposed, proposal.detail(id, number, null),
					Status.RUNNING, time, null, input, null, null);
		}

		RunJournal.Identity owner() {
			return recorder.owner();
		}

		void raw(Object result) {
			recorder.write("TOOL_RAW_RESULT", event, proposal.detail(id, number, "before_conversion"), Status.RUNNING,
					Instant.now(), null, null,
					result == null ? com.fasterxml.jackson.databind.node.NullNode.instance : result, null);
		}

		void business(Object actual) {
			recorder.write("TOOL_BUSINESS_ENTERED", event, proposal.detail(id, number, null), Status.RUNNING,
					Instant.now(), null, actual, null, null);
		}

		void finish(String value, Throwable error) {
			result = value;
			Status status = error != null ? RunJournal.failure(error) : outcome == null ? Status.COMPLETED
					: "cancelled".equals(outcome) ? Status.CANCELLED : Status.FAILED;
			if (error != null && serializationFailure(error))
				outcome = "serialization_error";
			recorder.write("TOOL_EXECUTION_" + status, event, proposal.detail(id, number, outcome), status, time,
					System.nanoTime() - clock, null, value, error);
			proposal.last = this;
		}

		private boolean serializationFailure(Throwable error) {
			Throwable cause = error;
			for (int depth = 0; cause != null && depth < 12; depth++, cause = cause.getCause()) {
				if (cause instanceof com.fasterxml.jackson.core.JsonProcessingException)
					return true;
			}
			return false;
		}

	}

	void propose(JsonNode body, UUID model, UUID attempt, UUID parent, int historySize) {
		int choice = 0;
		for (var candidate : body.path("choices")) {
			int index = 0;
			for (var item : candidate.at("/message/tool_calls")) {
				var proposal = new Proposal(model, attempt, parent, item.path("id").asText(null),
						item.at("/function/name").asText(null), item.at("/function/arguments").asText(null), index++,
						choice);
				proposal.historySize = historySize;
				proposals.add(proposal);
			}
			choice++;
		}
	}

	// ID 重用时不猜测。每个顶层调用拥有独立的历史，不共享其他 Run 的提议。
	Proposal find(String id, String name) {
		if (id == null || id.isBlank())
			return null;
		Proposal found = null;
		for (var candidate : proposals) {
			if (id.equals(candidate.external) && (name == null || name.equals(candidate.name))) {
				if (found != null)
					return null;
				found = candidate;
			}
		}
		return found;
	}

	record Delivery(UUID event, Interaction detail, Instant time, long clock) {
	}

	List<Delivery> deliver(JsonNode request, UUID receiver, UUID attempt, UUID parent) {
		if (request == null || proposals.isEmpty())
			return List.of();
		List<Delivery> pending = new ArrayList<>();
		int position = -1;
		for (JsonNode message : request.path("messages")) {
			position++;
			if (!"tool".equals(message.path("role").asText()))
				continue;
			Proposal tool = find(message.path("tool_call_id").asText(null), message.path("name").asText(null));
			// 输入已有的历史消息不能作为新结果的投递证据。
			if (tool == null || tool.last == null || position < tool.historySize)
				continue;
			var execution = tool.last;
			String content = message.path("content").asText(null);
			String change = execution.result == null ? "framework_result"
					: Objects.equals(content, execution.result) ? "unchanged" : "transformed";
			var detail = new Interaction(2, tool.model, attempt, execution.number, tool.id, execution.id, receiver,
					null, null, change);
			Instant time = Instant.now();
			long clock = System.nanoTime();
			UUID event = recorder.write("TOOL_RESULT_DELIVERY_STARTED", parent, detail, Status.RUNNING, time, null,
					message, null, null);
			pending.add(new Delivery(event, detail, time, clock));
		}
		return pending;
	}

	void confirm(List<Delivery> deliveries, Status status, Throwable error) {
		for (var delivery : deliveries) {
			recorder.write("TOOL_RESULT_DELIVERY_" + status, delivery.event, delivery.detail, status, delivery.time,
					System.nanoTime() - delivery.clock, null, null, error);
		}
	}

	private static ToolCallback wrap(ToolCallback callback, java.util.function.Function<String, Proposal> bind) {
		return new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return callback.getToolDefinition();
			}

			@Override
			public ToolMetadata getToolMetadata() {
				return callback.getToolMetadata();
			}

			@Override
			public String call(String input) {
				return invoke(input, () -> callback.call(input));
			}

			@Override
			public String call(String input, ToolContext context) {
				return invoke(input, () -> callback.call(input, context));
			}

			private String invoke(String input, Supplier<String> work) {
				var proposal = bind.apply(input);
				return proposal == null ? work.get() : proposal.invoke(input, work);
			}
		};
	}

	public static ToolCallback external(RunJournal journal, ToolCallback callback) {
		return wrap(callback, input -> {
			var tools = new JournalTools(journal.recorder(Context.current(), "mcp"));
			return tools.new Proposal(null, null, null, null, callback.getToolDefinition().name(), input, 0, 0) {
				@Override
				String invoke(String actual, Supplier<String> work) {
					try {
						String value = super.invoke(actual, work);
						tools.recorder.close(Status.COMPLETED, null);
						return value;
					}
					catch (RuntimeException | Error ex) {
						tools.recorder.close(RunJournal.failure(ex), ex);
						throw ex;
					}
				}
			};
		});
	}

	static ToolCallingManager manager() {
		return new ToolCallingManager() {
			private final ToolCallingManager delegate = ToolCallingManager.builder().build();

			@Override
			public List<ToolDefinition> resolveToolDefinitions(ToolCallingChatOptions options) {
				return delegate.resolveToolDefinitions(options);
			}

			@Override
			public ToolExecutionResult executeToolCalls(Prompt prompt, ChatResponse response) {
				var view = ToolCallReactiveContextHolder.getContext();
				Context parent = view == null ? Context.current()
						: view.getOrDefault(NodeTracingLifecycleListener.REACTOR_CONTEXT_KEY, Context.current());
				var session = InteractionSession.from(parent);
				if (session == null || !(prompt.getOptions() instanceof OpenAiChatOptions options)) {
					return delegate.executeToolCalls(prompt, response);
				}
				try (var scope = parent.makeCurrent()) {
					return session.tools.execute(delegate, prompt, response, options);
				}
			}
		};
	}

	private ToolExecutionResult execute(ToolCallingManager delegate, Prompt prompt, ChatResponse response,
			OpenAiChatOptions options) {
		var selected = response.getResults().stream().map(g -> g.getOutput()).filter(m -> m.hasToolCalls()).findFirst();
		if (selected.isEmpty())
			return delegate.executeToolCalls(prompt, response);
		var calls = selected.get().getToolCalls();
		// 1.1.2 按首个有工具的候选顺序同步执行。先按 ID 取提议，再验证回调名和参数。
		var position = new AtomicInteger();
		var copy = options.copy();
		copy.setToolCallbacks(options.getToolCallbacks().stream().map(callback -> wrap(callback, input -> {
			int offset = position.getAndIncrement();
			if (offset >= calls.size())
				return null;
			var call = calls.get(offset);
			Proposal proposal = find(call.id(), callback.getToolDefinition().name());
			if (proposal == null || !Objects.equals(input, call.arguments())) {
				recorder.write("TOOL_BINDING_UNRESOLVED", null,
						new Interaction(2, null, null, 0, null, null, null, null, null, "ambiguous"), Status.FAILED,
						Instant.now(), null, null, null, null);
				return null;
			}
			return proposal;
		})).toList());
		try {
			return delegate.executeToolCalls(new Prompt(prompt.getInstructions(), copy), response);
		}
		catch (IllegalStateException | IllegalArgumentException error) {
			int offset = position.get();
			if (offset < calls.size()) {
				var call = calls.get(offset);
				var proposal = find(call.id(), call.name());
				if (proposal != null && copy.getToolCallbacks()
					.stream()
					.noneMatch(cb -> cb.getToolDefinition().name().equals(call.name()))) {
					recorder.write("TOOL_RESOLUTION_ERROR", proposal.proposed, proposal.detail(null, 0, "not_found"),
							Status.FAILED, Instant.now(), null, null, null, error);
				}
			}
			throw error;
		}
	}

}
