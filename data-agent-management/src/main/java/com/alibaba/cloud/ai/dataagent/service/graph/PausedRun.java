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
package com.alibaba.cloud.ai.dataagent.service.graph;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次被用户暂停、等待恢复的图运行。字段都是简单类型，便于以后序列化成 JSON 放进 Redis / 数据库。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PausedRun {

	private String threadId;

	private String conversationId;

	private String agentId;

	private Instant pausedAt;

	/** 被打断的节点 id（checkpoint 的 nextNodeId），恢复时从它开始重跑。 */
	private String interruptedNode;

	/** 被打断节点已输出的那段内容的 stepId；它还没输出任何内容时为空。前端据此清掉半截输出。 */
	private String interruptedStepId;

	private Integer interruptedAttempt;

	/** 暂停时 StreamContext 的步骤序号，恢复后接着编号，避免 stepId 与暂停前重复。 */
	private int stepSequence;

	/** 暂停时 StreamContext 里每个节点（按流式输出的节点名）已执行的次数。 */
	@Builder.Default
	private Map<String, Integer> nodeAttempts = new HashMap<>();

	/** 暂停时前端时间线上的步骤，按出现顺序。 */
	@Builder.Default
	private List<StepRecord> steps = new ArrayList<>();

}
