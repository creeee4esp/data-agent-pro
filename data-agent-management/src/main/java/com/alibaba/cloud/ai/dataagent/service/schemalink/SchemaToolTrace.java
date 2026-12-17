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
package com.alibaba.cloud.ai.dataagent.service.schemalink;

import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletion;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.JournalTools;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

/** 只在一次同步 Schema 补全内存活。Spring AI 1.1.2 按第一个含工具的 choice 的列表顺序执行回调。 */
@Slf4j
public final class SchemaToolTrace {

	private static final ContextKey<SchemaToolTrace> KEY = ContextKey.named("schema-completion-tools");

	private static final String META = "langfuse.observation.metadata.";

	private final Instant start = Instant.now();

	private final List<Call> pending = new ArrayList<>();

	private Span completion;

	private Tracer tracer;

	private Call current;

	private int round;

	private int next;

	private int selected;

	private int proposed;

	private int executed;

	private int success;

	private int rejected;

	private int exhausted;

	private int failures;

	private int returned;

	private long nanos;

	private String outcome = "exception";

	Scope open() {
		return Context.current().with(KEY, this).makeCurrent();
	}

	void completion(String outcome) {
		this.outcome = outcome;
	}

	// 每次真实 Chat 尝试只进入一次。工具内部的模型请求不属于外层工具循环。
	public static void onChat(Context context, Tracer tracer, Span model, ChatCompletionRequest request,
			ChatCompletion response) {
		SchemaToolTrace trace = context.get(KEY);
		if (trace != null && trace.current == null) {
			safely(() -> trace.chat(context, tracer, model, request, response));
		}
	}

	private void chat(Context context, Tracer tracer, Span model, ChatCompletionRequest request, ChatCompletion response) {
		if (completion == null) {
			this.tracer = tracer;
			completion = tracer.spanBuilder("schema.completion").setStartTimestamp(start)
				.setParent(Span.fromContext(context).getSpanContext().isValid() ? context : context.with(model)).startSpan();
			identify(completion);
		}
		String modelId = model.getSpanContext().getSpanId();
		model.setAttribute(META + "model_call_id", modelId);
		model.setAttribute(META + "schema_completion_id", completion.getSpanContext().getSpanId());
		model.setAttribute(META + "model_round", round + 1L);
		if (!pending.isEmpty()) {
			confirmResults(request.messages(), model, response != null);
		}
		if (response == null) {
			return; // 同一轮重试沿用待回传的结果，不能重新执行或计数。
		}
		flush();
		round++;
		if (response.choices() == null) {
			return;
		}
		for (var choice : response.choices()) {
			var message = choice.message();
			if (message == null || message.toolCalls() == null || message.toolCalls().isEmpty()) {
				continue;
			}
			for (var tool : message.toolCalls()) {
				var function = tool.function();
				String name = function == null ? null : function.name();
				var call = new Call(model, tool.id(), name, function == null ? null : function.arguments());
				pending.add(call);
				proposed++;
				model.addEvent("tool.proposed", call.attributes());
			}
			if (selected == 0) {
				selected = pending.size();
			}
		}
	}

	// 只核对本轮末尾的 TOOL 消息。历史对话中即使有同名工具或复用 ID，也不能证明本次已回传。
	private void confirmResults(List<ChatCompletionMessage> messages, Span model, boolean accepted) {
		int offset = messages.size();
		while (offset > 0 && messages.get(offset - 1).role() == ChatCompletionMessage.Role.TOOL) {
			offset--;
		}
		for (int i = 0; i < selected && offset + i < messages.size(); i++) {
			var call = pending.get(i);
			var message = messages.get(offset + i);
			if (call.id == null || call.id.isBlank() || !call.id.equals(message.toolCallId())
					|| !Objects.equals(call.name, message.name()) || !(message.rawContent() instanceof String content)) {
				continue;
			}
			// Spring AI 的异常处理器可以把失败改写成 TOOL 消息，回调本身没有返回字符串。
			if (call.frameworkError) {
				call.result = content;
			}
			else if (!content.equals(call.result)) {
				continue;
			}
			call.delivery = accepted ? "accepted" : "unconfirmed";
			call.receiver = model.getSpanContext().getSpanId();
			if (accepted) {
				returned++;
				model.addEvent("tool.result_accepted", call.attributes());
			}
		}
	}

	ToolCallback observe(ToolCallback delegate) {
		return new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return delegate.getToolDefinition();
			}

			@Override
			public ToolMetadata getToolMetadata() {
				return delegate.getToolMetadata();
			}

			@Override
			public String call(String input) {
				return invoke(getToolDefinition().name(), input, () -> delegate.call(input));
			}

			@Override
			public String call(String input, ToolContext context) {
				return invoke(getToolDefinition().name(), input, () -> delegate.call(input, context));
			}
		};
	}

	private String invoke(String name, String input, Supplier<String> callback) {
		if (completion == null) {
			return callback.get();
		}
		// ToolCallback 没有 ID。只接受顺序、工具名和原始参数均一致的提议。
		Call call = next < selected ? pending.get(next++) : null;
		if (call == null || !Objects.equals(call.name, name) || !Objects.equals(call.arguments, input)) {
			call = new Call(null, null, name, input);
			pending.add(call);
		}
		current = call;
		call.callback = Instant.now();
		try {
			call.result = callback.get();
			if ("proposed".equals(call.status)) {
				call.status = "success";
			}
			return call.result;
		}
		catch (RuntimeException ex) {
			call.frameworkError = ex instanceof ToolExecutionException;
			failed(ex);
			throw ex;
		}
		finally {
			call.end = Instant.now();
			if (call.started != null) {
				call.duration = System.nanoTime() - call.beginNanos;
			}
			current = null;
		}
	}

	static void started(Object actual) {
		JournalTools.businessStarted(actual);
		var trace = Context.current().get(KEY);
		if (trace != null && trace.current != null) {
			trace.current.started = Instant.now();
			trace.current.beginNanos = System.nanoTime();
		}
	}

	static void outcome(String status) {
		JournalTools.outcome(status);
		var trace = Context.current().get(KEY);
		if (trace != null && trace.current != null) {
			trace.current.status = status;
		}
	}

	static void failed(RuntimeException failure) {
		JournalTools.outcome("exception");
		var trace = Context.current().get(KEY);
		if (trace == null || trace.current == null) {
			return;
		}
		// MethodToolCallback 包装反射异常，SQL runner 再包装一次底层连接异常。
		Throwable cause = failure;
		for (int i = 0; i < 3 && cause != null; i++, cause = cause.getCause()) {
			if (cause instanceof CancellationException || cause instanceof InterruptedException) {
				outcome("cancelled");
				return;
			}
			if (cause instanceof SQLTransientConnectionException || cause instanceof SQLNonTransientConnectionException) {
				outcome("unavailable");
				return;
			}
		}
		outcome(trace.current.started == null && failure instanceof ToolExecutionException ? "rejected" : "exception");
	}

	private void identify(Span span) {
		var node = NodeTracingLifecycleListener.nodeIdentity(Context.current());
		if (node != null) {
			span.setAttribute(META + "graph_run_id", node.runId());
			span.setAttribute(META + "agent_node", node.nodeId());
			span.setAttribute(META + "node_attempt", Integer.toString(node.attempt()));
		}
	}

	private void flush() {
		for (var call : pending) {
			if (call.started != null) {
				executed++;
				nanos += call.duration;
			}
			switch (call.status) {
				case "proposed" -> { }
				case "success" -> success++;
				case "rejected" -> rejected++;
				case "budget_exceeded" -> exhausted++;
				default -> failures++;
			}
			safely(() -> export(call));
		}
		pending.clear();
		next = 0;
		selected = 0;
	}

	private void export(Call call) {
		var parent = call.model == null ? completion : call.model;
		var span = tracer.spanBuilder("schema.tool").setParent(Context.root().with(parent))
			.setStartTimestamp(call.callback == null ? call.proposal : call.callback).startSpan();
		try {
			identify(span);
			span.setAttribute("langfuse.observation.type", "tool");
			span.setAttribute(META + "schema_completion_id", completion.getSpanContext().getSpanId());
			span.setAttribute(META + "tool_name", call.safeName());
			span.setAttribute(META + "tool_purpose", switch (call.safeName()) {
				case "retrieve_schema" -> "search_columns";
				case "describe_tables" -> "inspect_columns";
				case "expand_family" -> "list_family_members";
				case "explore_schema" -> "preview_query";
				case "verify_schema" -> "validate_query";
				default -> "unknown";
			});
			span.setAttribute(META + "tool_status", call.status);
			span.setAttribute(META + "proposed", call.model != null);
			span.setAttribute(META + "callback_started", call.callback != null);
			span.setAttribute(META + "executed", call.started != null);
			span.setAttribute(META + "result_delivery", call.delivery);
			if (call.model != null) {
				span.setAttribute(META + "model_call_id", call.model.getSpanContext().getSpanId());
				span.setAttribute(META + "model_round", round);
			}
			if (call.id != null && !call.id.isBlank()) {
				span.setAttribute(META + "tool_call_id_sha256", hash(call.id));
			}
			if (call.receiver != null) {
				span.setAttribute(META + "receiver_model_call_id", call.receiver);
			}
			if (call.started != null) {
				span.addEvent("tool.started", call.started);
				span.setAttribute(META + "execution_ns", call.duration);
			}
			if (call.arguments != null) {
				span.setAttribute(META + "argument_chars", call.arguments.length());
			}
			if (call.result != null) {
				span.setAttribute(META + "result_chars", call.result.length());
				span.setAttribute(META + "result_kind", call.frameworkError ? "framework_error" : "callback");
			}
			if (call.end != null) {
				span.addEvent("tool.finished", call.end);
				span.setStatus("success".equals(call.status) ? StatusCode.OK : StatusCode.ERROR);
			}
		}
		finally {
			span.end(call.end == null ? call.proposal : call.end);
		}
	}

	void finish() {
		if (completion == null) {
			return;
		}
		safely(() -> {
			try {
				flush();
				completion.setAttribute(META + "completion_status", outcome);
				completion.setAttribute(META + "warm_fallback", !"success".equals(outcome));
				completion.setAttribute(META + "tool_proposed", proposed);
				completion.setAttribute(META + "tool_executed", executed);
				completion.setAttribute(META + "tool_success", success);
				completion.setAttribute(META + "tool_failed", failures);
				completion.setAttribute(META + "tool_rejected", rejected);
				completion.setAttribute(META + "tool_budget_exceeded", exhausted);
				completion.setAttribute(META + "tool_results_accepted", returned);
				completion.setAttribute(META + "tool_execution_ns", nanos);
				if (executed > 0) {
					completion.setAttribute(META + "tool_average_ns", nanos / executed);
				}
			}
			finally {
				completion.end();
			}
		});
	}

	private static void safely(Runnable observation) {
		try {
			observation.run();
		}
		catch (RuntimeException e) {
			log.warn("Schema tool observation failed ({})", e.getClass().getSimpleName());
		}
	}

	private static String hash(String id) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(id.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static final class Call {

		final Span model;

		final String id;

		final String name;

		final String arguments;

		final Instant proposal = Instant.now();

		String status = "proposed";

		String delivery = "not_observed";

		Instant callback;

		Instant started;

		Instant end;

		long beginNanos;

		long duration;

		String result;

		boolean frameworkError;

		String receiver;

		Call(Span model, String id, String name, String arguments) {
			this.model = model;
			this.id = id;
			this.name = name;
			this.arguments = arguments;
		}

		String safeName() {
			return SchemaCompletionTools.TOOL_GUIDES.containsKey(name) ? name : "unregistered";
		}

		Attributes attributes() {
			var attributes = Attributes.builder().put("tool_name", safeName());
			if (id != null && !id.isBlank()) {
				attributes.put("tool_call_id_sha256", hash(id));
			}
			return attributes.build();
		}

	}

}
