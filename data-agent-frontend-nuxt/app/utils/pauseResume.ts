/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import type { GraphNodeResponse } from '../services/graph/index';

/** 用户暂停运行后，前端记住的信息（来自后端 PAUSED 事件） */
export interface PausedRunInfo {
	threadId: string;
	/** 被打断的节点 id，例如 SQL_GENERATE_NODE */
	node: string;
	/** 被打断节点已输出的那段内容的 stepId；它还没输出内容时为空 */
	stepId?: string;
}

/** 恢复时一次提示的最大字数，与后端一致 */
export const MAX_STEER_TEXT_LENGTH = 2000;

const NODE_LABELS: Record<string, string> = {
	INTENT_RECOGNITION_NODE: '意图识别',
	EVIDENCE_RECALL_NODE: '召回业务知识',
	QUERY_ENHANCE_NODE: '理解问题',
	SCHEMA_RECALL_NODE: '召回表',
	TABLE_RELATION_NODE: '分析表关系',
	FEASIBILITY_ASSESSMENT_NODE: '可行性评估',
	PLANNER_NODE: '制定计划',
	PLAN_EXECUTOR_NODE: '执行计划',
	SQL_GENERATE_NODE: '生成 SQL',
	SQL_GUARD_NODE: 'SQL 安全校验',
	SEMANTIC_CONSISTENCY_NODE: 'SQL 语义校验',
	SQL_EXECUTE_NODE: '执行 SQL',
	PYTHON_GENERATE_NODE: '生成 Python 代码',
	PYTHON_EXECUTE_NODE: '执行 Python 代码',
	PYTHON_ANALYZE_NODE: '分析运行结果',
	REPORT_GENERATOR_NODE: '生成报告',
};

/** 节点 id 的中文名；不认识的节点原样返回 */
export function pausedNodeLabel(node: string | undefined): string {
	if (!node) return '';
	return NODE_LABELS[node] ?? node;
}

/**
 * 恢复时（收到 RESUMED）删掉从 stepId 那一步开始（含）到末尾的所有输出：回退时这些步骤都会重跑。
 * stepId 为空或找不到时原样返回。
 */
export function removeStepsFrom(
	blocks: GraphNodeResponse[][],
	stepId: string | undefined,
): GraphNodeResponse[][] {
	if (!stepId) return [...blocks];
	const index = blocks.findIndex((block) => block[0]?.stepId === stepId);
	return index < 0 ? [...blocks] : blocks.slice(0, index);
}
