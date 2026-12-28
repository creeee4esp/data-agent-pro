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
package com.alibaba.cloud.ai.dataagent.enums;

/**
 * 轮次产物的类型（spec 4.3）。STEP 级别的产物按计划步骤号存，其余按整轮存（step_no = 0）。
 */
public enum ArtifactKind {

	/** 最终计划：{"thoughtProcess", "steps": [{"step", "tool", "instruction"}]} */
	PLAN,

	/** 运行中补充的提示：{"items": [{"seq", "text", "atNode", "time"}]} */
	STEERING,

	/**
	 * 选中的表：{"dialect", "tables": [{"name", "columns"}]}。复用时按表名重新生成表结构和语义模型提示，这里不存
	 */
	SCHEMA,

	/** 步骤级：{"instruction", "sql"} */
	SQL,

	/** 步骤级：{"columns", "rowCount", "rows", "truncated"}；rows 最多 turn.result-max-rows 行 */
	RESULT,

	/** 闲聊回复、无法回答的原因：{"text"} */
	ANSWER,

	/**
	 * 这一轮的分析口径（问题改写节点输出）：{"resolvedQuery", "metrics", "dimensions", "filters",
	 * "timeRange", "compareTo"}
	 */
	FRAME,

	/**
	 * 这一轮作为追问是怎么处理的：{"changes", "needsNewData", "aboutPreviousResult", "rule",
	 * "executed", "reused", "skippedNodes", "userForced", "fallback"}。追问类型和依赖哪一轮记在
	 * chat_turn 上，这里不重复
	 */
	ROUTE

}
