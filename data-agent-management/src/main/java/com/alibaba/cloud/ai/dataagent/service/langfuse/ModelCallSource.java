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
package com.alibaba.cloud.ai.dataagent.service.langfuse;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;

import java.util.Locale;

/** 由业务入口设置的用途，与供应商、模型类型及线程无关。 */
public enum ModelCallSource {

	AGENT_RUNTIME, BACKGROUND_SUMMARY, SESSION_TITLE, EMBEDDING_RUNTIME, OFFLINE_INDEXING, ADMIN_CONNECTIVITY_TEST, UNKNOWN;

	private static final ContextKey<ModelCallSource> KEY = ContextKey.named("data-agent-call-source");

	private static final ContextKey<String> TRIGGER = ContextKey.named("data-agent-trigger-trace");

	public static String triggerTraceId(Context context) {
		return context.get(TRIGGER);
	}

	// 提交后台任务时只带触发标识，不把前台 Span、节点和累加器带入后台线程。
	public Context backgroundContext() {
		Context detached = attach(Context.root());
		var trigger = Span.current().getSpanContext();
		return trigger.isValid() ? detached.with(TRIGGER, trigger.getTraceId()) : detached;
	}

	public String value() {
		return name().toLowerCase(Locale.ROOT);
	}

	public static ModelCallSource from(Context context) {
		ModelCallSource source = context.get(KEY);
		return source == null ? UNKNOWN : source;
	}

	public Context attach(Context context) {
		return context.with(KEY, this);
	}

	public Scope open() {
		return attach(Context.current()).makeCurrent();
	}

	// 只有明确来自在线图执行的向量查询才能切换为在线 Embedding。
	public static Scope vectorQuery() {
		return from(Context.current()) == AGENT_RUNTIME ? EMBEDDING_RUNTIME.open() : Scope.noop();
	}

	// 只隔离本次模型 Span，不清除业务线程上其他组件的上下文。
	public Context modelParent(Context captured) {
		return switch (this) {
			case BACKGROUND_SUMMARY, SESSION_TITLE, OFFLINE_INDEXING, ADMIN_CONNECTIVITY_TEST -> Context.root();
			default -> captured;
		};
	}

}
