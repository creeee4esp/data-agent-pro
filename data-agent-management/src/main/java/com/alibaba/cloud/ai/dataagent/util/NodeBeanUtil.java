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
package com.alibaba.cloud.ai.dataagent.util;

import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmCallContext;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.EdgeAction;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import lombok.AllArgsConstructor;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

/**
 * 管理Node Bean
 *
 * @author vlsmb
 * @since 2025/9/28
 */
@Component
@AllArgsConstructor
public class NodeBeanUtil {

	private final ApplicationContext context;

	public <T extends NodeAction> NodeAction getNodeBean(Class<T> clazz) {
		return context.getBean(clazz);
	}

	/**
	 * 节点执行期间，把该节点的 Langfuse span 设为 OTel 当前 span，节点里的大模型调用就能挂到它下面。
	 * <p>
	 * Graph 先调用监听器的 before()（创建节点 span），再在同一线程上调用这里的 apply()；同步节点在 apply() 返回前就执行完，
	 * 所以作用域在同一线程内打开、关闭。
	 */
	public <T extends NodeAction> AsyncNodeActionWithConfig getNodeBeanAsync(Class<T> clazz) {
		return getNodeBeanAsync(null, clazz);
	}

	/**
	 * 同 {@link #getNodeBeanAsync(Class)}，另外在上下文里记下节点 id，模型调用可以据此按节点调整参数（见
	 * {@link LlmCallContext}）。
	 */
	public <T extends NodeAction> AsyncNodeActionWithConfig getNodeBeanAsync(String nodeId, Class<T> clazz) {
		AsyncNodeAction action = AsyncNodeAction.node_async(getNodeBean(clazz));
		return (state, config) -> {
			Context nodeContext = context.getBean(NodeTracingLifecycleListener.class).nodeContext(config);
			try (Scope ignored = LlmCallContext.withNode(nodeContext, nodeId).makeCurrent()) {
				return action.apply(state);
			}
		};
	}

	public <T extends EdgeAction> EdgeAction getEdgeBean(Class<T> clazz) {
		return context.getBean(clazz);
	}

	public <T extends EdgeAction> AsyncEdgeAction getEdgeBeanAsync(Class<T> clazz) {
		return AsyncEdgeAction.edge_async(getEdgeBean(clazz));
	}

}
