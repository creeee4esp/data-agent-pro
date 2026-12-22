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
package com.alibaba.cloud.ai.dataagent.service.graph.rewind;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一个可以回退到的位置：时间顺序 checkpoint 列表里的一个下标，从那个 checkpoint 的 nextNodeId 开始重跑。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class RewindCandidate {

	/** C1、C2 …，按时间顺序；最后一个是"当前节点"（不回退） */
	private String id;

	private String nodeId;

	/** 计划步骤，只对每个计划步骤都会跑一次的节点有值 */
	private Integer planStep;

	/** 在时间顺序 checkpoint 列表里的下标 */
	private int checkpointIndex;

	/** 给人看的名字，例如"第 2 步：生成 SQL" */
	private String label;

	/** 回退到这里时前端从哪一步开始删（含）；为空表示不删 */
	private String dropFromStepId;

	/** 回退到这里是否要清掉多轮记忆里本轮已收到的计划 */
	private boolean resetsPlan;

	/** 是否就是被打断的那个节点（不回退） */
	private boolean current;

}
