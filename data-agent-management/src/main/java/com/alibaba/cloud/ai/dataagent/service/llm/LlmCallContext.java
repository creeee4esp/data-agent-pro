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
package com.alibaba.cloud.ai.dataagent.service.llm;

import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;

/**
 * 在 OTel 上下文里记录"当前正在执行哪个图节点"，供模型调用按节点使用不同参数（比如关闭推理）。
 * <p>
 * 节点执行期间由 {@code NodeBeanUtil} 写入；{@code StreamLlmService} 在被调用的那一刻读取。上下文会被传到回调和其他线程里 （见
 * FluxUtil 等处的 Context.wrap），所以回调里发起的调用也能拿到节点 id。
 */
public final class LlmCallContext {

	private static final ContextKey<String> NODE_ID = ContextKey.named("data-agent-node-id");

	private LlmCallContext() {

	}

	/**
	 * 返回带上节点id的上下文; nodeId为空时原样返回
	 */
	public static Context withNode(Context context, String nodeId) {
		return nodeId == null ? context : context.with(NODE_ID, nodeId);
	}

	/**
	 * 读取上下文里的节点id; 不在任何节点里时返回 null
	 */
	public static String nodeId(Context context) {
		return context.get(NODE_ID);

	}

}
