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

import com.alibaba.cloud.ai.dataagent.config.OpenTelemetryConfig;
import com.alibaba.cloud.ai.dataagent.dto.GraphRequest;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LangfuseServiceTest {

	@Mock
	private Tracer tracer;

	@Mock
	private SpanBuilder spanBuilder;

	@Mock
	private Span span;

	private LangfuseService langfuseService;

	/**
	 * 用给定的 enabled 构造 {@link LangfuseService}。enabled 现在从 {@link OpenTelemetryConfig}
	 * （{@code @ConfigurationProperties} 单一来源）读取，测试里直接构造该配置对象注入。
	 */
	private LangfuseService service(boolean enabled) {
		OpenTelemetryConfig config = new OpenTelemetryConfig();
		config.setEnabled(enabled);
		return new LangfuseService(tracer, config);
	}

	@BeforeEach
	void setUp() {
		langfuseService = service(true);
	}

	@Test
	void startLLMSpan_disabled_returnsInvalidSpan() {
		LangfuseService disabledService = service(false);
		GraphRequest request = new GraphRequest();
		request.setQuery("test");

		Span result = disabledService.startLLMSpan("test-span", request);

		assertFalse(result.isRecording());
	}

	/**
	 * 禁用时 {@code startLLMSpan} 必须在触碰任何静态注册表之前就返回，绝不登记根 span。
	 *
	 * <p>
	 * 这是本次内存泄漏修复的行为契约：此前 {@code enabled} 绑定了错误的配置键（默认 true），导致禁用状态下仍向 {@code ROOT_SPANS}
	 * 写入却永不清理。改为从 {@link OpenTelemetryConfig} （已有的 {@code @ConfigurationProperties}
	 * 单一来源）读取 {@code enabled} 后，禁用路径不再登记，泄漏消除。
	 */
	@Test
	void startLLMSpan_disabled_doesNotRegisterRootSpanLeak() {
		LangfuseService disabledService = service(false);
		GraphRequest request = new GraphRequest();
		request.setQuery("test");
		request.setThreadId("disabled-thread");

		disabledService.startLLMSpan("test-span", request);

		assertNull(disabledService.getRootSpan("disabled-thread"),
				"disabled service must not register a root span (memory leak guard)");
	}

	@Test
	void startLLMSpan_enabled_returnsSpan() {
		GraphRequest request = new GraphRequest();
		request.setQuery("test query");
		request.setAgentId("agent-1");
		request.setThreadId("thread-1");

		when(tracer.spanBuilder("test-span")).thenReturn(spanBuilder);
		when(spanBuilder.setSpanKind(any())).thenReturn(spanBuilder);
		when(spanBuilder.setParent(any())).thenReturn(spanBuilder);
		when(spanBuilder.startSpan()).thenReturn(span);

		Span result = langfuseService.startLLMSpan("test-span", request);

		assertNotNull(result);
		assertEquals(span, result);
		verify(tracer).spanBuilder("test-span");
	}

	@Test
	void startLLMSpan_exceptionInTracer_returnsInvalidSpan() {
		GraphRequest request = new GraphRequest();
		when(tracer.spanBuilder(anyString())).thenThrow(new RuntimeException("tracer error"));

		Span result = langfuseService.startLLMSpan("test", request);
		assertFalse(result.isRecording());
	}

	@Test
	void endSpanSuccess_disabled_doesNothing() {
		LangfuseService disabledService = service(false);
		disabledService.endSpanSuccess(span, "thread", "output");
		verify(span, never()).end();
	}

	@Test
	void endSpanSuccess_nullSpan_doesNothing() {
		assertDoesNotThrow(() -> langfuseService.endSpanSuccess(null, "thread", "output"));
		verifyNoInteractions(tracer, span);
	}

	@Test
	void endSpanSuccess_validSpan_endsSpan() {
		when(span.isRecording()).thenReturn(true);

		langfuseService.endSpanSuccess(span, "thread-end", "test output");

		verify(span).setStatus(any());
		verify(span).end();
	}

	@Test
	void endSpanError_disabled_doesNothing() {
		LangfuseService disabledService = service(false);
		disabledService.endSpanError(span, "thread", new RuntimeException("err"));
		verify(span, never()).end();
	}

	@Test
	void endSpanError_validSpan_recordsException() {
		when(span.isRecording()).thenReturn(true);
		RuntimeException error = new RuntimeException("test error");

		langfuseService.endSpanError(span, "thread-err", error);

		verify(span).recordException(error);
		verify(span).end();
	}

	@Test
	void endSpanError_nullErrorMessage_handlesGracefully() {
		when(span.isRecording()).thenReturn(true);
		RuntimeException error = new RuntimeException((String) null);

		langfuseService.endSpanError(span, "thread-err", error);

		verify(span).end();
	}

	// --- 根 span 注册表（供节点级子 span 找父 span） ---

	@Test
	void getRootSpan_returnsSpanRegisteredByStartLLMSpan() {
		GraphRequest request = requestWithThreadId("root-thread");
		stubTracer();

		langfuseService.startLLMSpan("graph-stream", request);

		assertSame(span, langfuseService.getRootSpan("root-thread"));
	}

	@Test
	void getRootSpan_returnsNullForUnknownOrNullThreadId() {
		assertNull(langfuseService.getRootSpan("never-started"));
		assertNull(langfuseService.getRootSpan(null));
	}

	@Test
	void getRootSpan_returnsNullAfterSpanSuccessfullyEnded() {
		GraphRequest request = requestWithThreadId("ending-thread");
		stubTracer();
		when(span.isRecording()).thenReturn(true);
		langfuseService.startLLMSpan("graph-stream", request);

		langfuseService.endSpanSuccess(span, "ending-thread", "done");

		assertNull(langfuseService.getRootSpan("ending-thread"),
				"root span must be de-registered so late node callbacks cannot attach to a finished span");
	}

	@Test
	void getRootSpan_returnsNullAfterSpanEndedWithError() {
		GraphRequest request = requestWithThreadId("failing-thread");
		stubTracer();
		when(span.isRecording()).thenReturn(true);
		langfuseService.startLLMSpan("graph-stream", request);

		langfuseService.endSpanError(span, "failing-thread", new RuntimeException("boom"));

		assertNull(langfuseService.getRootSpan("failing-thread"));
	}

	@Test
	void getRootSpan_notRegisteredWhenLangfuseDisabled() {
		LangfuseService disabled = service(false);

		disabled.startLLMSpan("graph-stream", requestWithThreadId("disabled-thread"));

		assertNull(disabled.getRootSpan("disabled-thread"));
	}

	// --- 活跃 token 累加器（按 attempt 分离节点级 token） ---

	@Test
	void forgetRootSpan_removesRootSpan() {
		GraphRequest request = requestWithThreadId("forget-thread");
		stubTracer();
		langfuseService.startLLMSpan("graph-stream", request);

		LangfuseService.forgetRootSpan("forget-thread");

		assertNull(langfuseService.getRootSpan("forget-thread"));
	}

	@Test
	void forgetRootSpan_toleratesNullThreadId() {
		assertDoesNotThrow(() -> LangfuseService.forgetRootSpan(null));
	}

	// --- helpers ---

	/**
	 * 请求各字段为 null / threadId 缺失时的降级路径：既不能抛异常，也不能往注册表里塞 null key。
	 */
	@Test
	void startLLMSpan_withAllNullRequestFields_doesNotThrowAndSkipsRegistration() {
		stubTracer();
		GraphRequest blank = new GraphRequest();

		Span result = langfuseService.startLLMSpan("graph-stream", blank);

		assertSame(span, result);
		assertNull(langfuseService.getRootSpan(null));
	}

	@Test
	void endSpanSuccess_nullOutput_isRecordedAsEmptyString() {
		when(span.isRecording()).thenReturn(true);

		langfuseService.endSpanSuccess(span, "null-output-thread", null);

		verify(span).setAttribute(AttributeKey.stringKey("output.value"), "");
		verify(span).end();
	}

	@Test
	void endSpanSuccess_nonRecordingSpan_doesNothing() {
		when(span.isRecording()).thenReturn(false);

		langfuseService.endSpanSuccess(span, "thread", "out");

		verify(span, never()).end();
	}

	@Test
	void endSpanError_nullSpanOrNonRecording_doesNothing() {
		langfuseService.endSpanError(null, "thread", new RuntimeException("x"));
		when(span.isRecording()).thenReturn(false);

		langfuseService.endSpanError(span, "thread", new RuntimeException("x"));

		verify(span, never()).end();
	}

	/**
	 * threadId 为 null 时不得触碰注册表（否则 ConcurrentHashMap 会因 null key 抛 NPE）。
	 */
	@Test
	void endSpan_withNullThreadId_doesNotThrow() {
		when(span.isRecording()).thenReturn(true);

		assertDoesNotThrow(() -> langfuseService.endSpanSuccess(span, null, "out"));

		verify(span).end();
	}

	/** token 不再记在根 span 上：由每次模型调用的 generation span 记录（LlmTracingAdvisor）。 */
	@Test
	void endSpanSuccess_doesNotWriteTokenAttributes() {
		when(span.isRecording()).thenReturn(true);

		langfuseService.endSpanSuccess(span, "thread", "out");

		verify(span, never()).setAttribute(eq(AttributeKey.longKey("gen_ai.usage.total_tokens")), anyLong());
	}

	/**
	 * span.setAttribute 抛异常时必须被 catch 住，且仍要 end()，否则 span 永远挂着。
	 */
	@Test
	void endSpanSuccess_exceptionFromSpan_isSwallowedAndSpanStillEnded() {
		when(span.isRecording()).thenReturn(true);
		when(span.setAttribute(AttributeKey.stringKey("output.value"), "out"))
			.thenThrow(new RuntimeException("span rejected"));

		assertDoesNotThrow(() -> langfuseService.endSpanSuccess(span, "boom-thread", "out"));

		verify(span).end();
	}

	@Test
	void endSpanError_exceptionFromSpan_isSwallowedAndSpanStillEnded() {
		when(span.isRecording()).thenReturn(true);
		when(span.setAttribute(AttributeKey.stringKey("error.type"), "RuntimeException"))
			.thenThrow(new RuntimeException("span rejected"));

		assertDoesNotThrow(() -> langfuseService.endSpanError(span, "boom-thread", new RuntimeException("orig")));

		verify(span).end();
	}

	private GraphRequest requestWithThreadId(String threadId) {
		GraphRequest request = new GraphRequest();
		request.setQuery("q");
		request.setThreadId(threadId);
		return request;
	}

	private void stubTracer() {
		when(tracer.spanBuilder(anyString())).thenReturn(spanBuilder);
		when(spanBuilder.setSpanKind(any())).thenReturn(spanBuilder);
		when(spanBuilder.setParent(any())).thenReturn(spanBuilder);
		when(spanBuilder.startSpan()).thenReturn(span);
	}

}
