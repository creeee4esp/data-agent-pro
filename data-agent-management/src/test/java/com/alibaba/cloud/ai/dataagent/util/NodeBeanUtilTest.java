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
package com.alibaba.cloud.ai.dataagent.util;

import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmCallContext;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.EdgeAction;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NodeBeanUtilTest {

	@Mock
	private ApplicationContext context;

	private NodeBeanUtil nodeBeanUtil;

	@BeforeEach
	void setUp() {
		nodeBeanUtil = new NodeBeanUtil(context);
	}

	@Test
	void testGetNodeBean() {
		TestNodeAction expected = new TestNodeAction();
		when(context.getBean(TestNodeAction.class)).thenReturn(expected);

		NodeAction result = nodeBeanUtil.getNodeBean(TestNodeAction.class);
		assertSame(expected, result);
	}

	@Test
	void testGetNodeBeanAsync() {
		TestNodeAction expected = new TestNodeAction();
		when(context.getBean(TestNodeAction.class)).thenReturn(expected);
		NodeTracingLifecycleListener listener = mock(NodeTracingLifecycleListener.class);
		when(context.getBean(NodeTracingLifecycleListener.class)).thenReturn(listener);
		when(listener.nodeContext(any())).thenReturn(Context.current());

		assertEquals(java.util.Map.of(),
				nodeBeanUtil.getNodeBeanAsync(TestNodeAction.class)
					.apply(new com.alibaba.cloud.ai.graph.OverAllState(), RunnableConfig.builder().build())
					.join());
		verify(context).getBean(TestNodeAction.class);
	}

	/** 节点执行期间，监听器给出的节点 span 是 OTel 当前 span；执行完恢复原来的上下文。 */
	@Test
	void getNodeBeanAsync_runsNodeWithNodeSpanAsCurrent() {
		Span nodeSpan = Span.wrap(SpanContext.create("0af7651916cd43dd8448eb211c80319c", "b7ad6b7169203331",
				TraceFlags.getSampled(), TraceState.getDefault()));
		SpanCapturingNodeAction action = new SpanCapturingNodeAction();
		when(context.getBean(SpanCapturingNodeAction.class)).thenReturn(action);
		NodeTracingLifecycleListener listener = mock(NodeTracingLifecycleListener.class);
		when(context.getBean(NodeTracingLifecycleListener.class)).thenReturn(listener);
		when(listener.nodeContext(any())).thenReturn(Context.current().with(nodeSpan));

		nodeBeanUtil.getNodeBeanAsync(SpanCapturingNodeAction.class)
			.apply(new com.alibaba.cloud.ai.graph.OverAllState(), RunnableConfig.builder().threadId("t").build())
			.join();

		assertEquals(nodeSpan.getSpanContext(), action.seen.getSpanContext());
		assertFalse(Span.current().getSpanContext().isValid());
	}

	/** 带节点 id 注册时，节点执行期间上下文里能读到这个 id（模型调用据此按节点调整参数）。 */
	@Test
	void getNodeBeanAsync_withNodeId_exposesNodeIdDuringExecution() {
		NodeIdCapturingAction action = new NodeIdCapturingAction();
		when(context.getBean(NodeIdCapturingAction.class)).thenReturn(action);
		NodeTracingLifecycleListener listener = mock(NodeTracingLifecycleListener.class);
		when(context.getBean(NodeTracingLifecycleListener.class)).thenReturn(listener);
		when(listener.nodeContext(any())).thenReturn(Context.current());

		nodeBeanUtil.getNodeBeanAsync("FEASIBILITY_ASSESSMENT_NODE", NodeIdCapturingAction.class)
			.apply(new com.alibaba.cloud.ai.graph.OverAllState(), RunnableConfig.builder().build())
			.join();

		assertEquals("FEASIBILITY_ASSESSMENT_NODE", action.seen);
		assertNull(LlmCallContext.nodeId(Context.current()));
	}

	static class NodeIdCapturingAction implements NodeAction {

		String seen;

		@Override
		public java.util.Map<String, Object> apply(com.alibaba.cloud.ai.graph.OverAllState state) {
			seen = LlmCallContext.nodeId(Context.current());
			return java.util.Map.of();
		}

	}

	@Test
	void testGetEdgeBean() {
		TestEdgeAction expected = new TestEdgeAction();
		when(context.getBean(TestEdgeAction.class)).thenReturn(expected);

		EdgeAction result = nodeBeanUtil.getEdgeBean(TestEdgeAction.class);
		assertSame(expected, result);
	}

	@Test
	void testGetEdgeBeanAsync() {
		TestEdgeAction expected = new TestEdgeAction();
		when(context.getBean(TestEdgeAction.class)).thenReturn(expected);

		assertEquals("",
				nodeBeanUtil.getEdgeBeanAsync(TestEdgeAction.class)
					.apply(new com.alibaba.cloud.ai.graph.OverAllState())
					.join());
		verify(context).getBean(TestEdgeAction.class);
	}

	static class TestNodeAction implements NodeAction {

		@Override
		public java.util.Map<String, Object> apply(com.alibaba.cloud.ai.graph.OverAllState state) {
			return java.util.Map.of();
		}

	}

	static class SpanCapturingNodeAction implements NodeAction {

		Span seen;

		@Override
		public java.util.Map<String, Object> apply(com.alibaba.cloud.ai.graph.OverAllState state) {
			seen = Span.current();
			return java.util.Map.of();
		}

	}

	static class TestEdgeAction implements EdgeAction {

		@Override
		public String apply(com.alibaba.cloud.ai.graph.OverAllState state) {
			return "";
		}

	}

}
