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
package com.alibaba.cloud.ai.dataagent.constant;

/**
 * @author zhangshenghang
 */
public final class Constant {

	private Constant() {

	}

	public static final String PROJECT_PROPERTIES_PREFIX = "spring.ai.alibaba.data-agent";

	public static final String INPUT_KEY = "input";

	public static final String AGENT_ID = "agentId";

	public static final String DATASOURCE_ID = "datasourceId";

	/** 本轮的轮次ID（chat_turn.id），新问题开始时写入状态，回退分叉会随状态复制 */
	public static final String TURN_ID = "TURN_ID";

	public static final String MULTI_TURN_CONTEXT = "MULTI_TURN_CONTEXT";

	public static final String RESULT = "result";

	public static final String FINAL_ANSWER = "final_answer";

	public static final String NL2SQL_GRAPH_NAME = "nl2sqlGraph";

	public static final String INTENT_RECOGNITION_NODE_OUTPUT = "INTENT_RECOGNITION_NODE_OUTPUT";

	public static final String QUERY_ENHANCE_NODE_OUTPUT = "QUERY_ENHANCE_NODE_OUTPUT";

	public static final String FEASIBILITY_ASSESSMENT_NODE_OUTPUT = "FEASIBILITY_ASSESSMENT_NODE_OUTPUT";

	public static final String EVIDENCE = "EVIDENCE";

	public static final String TABLE_DOCUMENTS_FOR_SCHEMA_OUTPUT = "TABLE_DOCUMENTS_FOR_SCHEMA";

	public static final String SCHEMA_RECALL_NODE_OUTPUT = "SCHEMA_RECALL_NODE_OUTPUT";

	public static final String COLUMN_DOCUMENTS__FOR_SCHEMA_OUTPUT = "COLUMN_DOCUMENTS__FOR_SCHEMA_OUTPUT";

	public static final String TABLE_RELATION_OUTPUT = "TABLE_RELATION_OUTPUT";

	public static final String TABLE_RELATION_EXCEPTION_OUTPUT = "TABLE_RELATION_EXCEPTION_OUTPUT";

	public static final String TABLE_RELATION_RETRY_COUNT = "TABLE_RELATION_RETRY_COUNT";

	public static final String GENEGRATED_SEMANTIC_MODEL_PROMPT = "GENEGRATED_SEMANTIC_MODEL_PROMPT";

	public static final String SQL_GENERATE_OUTPUT = "SQL_GENERATE_OUTPUT";

	public static final String SQL_GENERATE_SCHEMA_MISSING_ADVICE = "SQL_GENERATE_SCHEMA_MISSING_ADVICE";

	public static final String SQL_GENERATE_COUNT = "SQL_GENERATE_COUNT";

	// 重新生成SQL的原因
	public static final String SQL_REGENERATE_REASON = "SQL_REGENERATE_REASON";

	public static final String SEMANTIC_CONSISTENCY_NODE_OUTPUT = "SEMANTIC_CONSISTENCY_NODE_OUTPUT";

	// SQL 安全校验节点输出：是否通过
	public static final String SQL_GUARD_NODE_OUTPUT = "SQL_GUARD_NODE_OUTPUT";

	public static final String PLANNER_NODE_OUTPUT = "PLANNER_NODE_OUTPUT";

	public static final String SQL_EXECUTE_NODE_OUTPUT = "SQL_EXECUTE_NODE_OUTPUT";

	// dialect
	public static final String DB_DIALECT_TYPE = "DB_DIALECT_TYPE";

	// Plan当前需要执行的步骤编号
	public static final String PLAN_CURRENT_STEP = "PLAN_CURRENT_STEP";

	// Plan下一个需要进入的节点
	public static final String PLAN_NEXT_NODE = "PLAN_NEXT_NODE";

	// Plan validation
	public static final String PLAN_VALIDATION_STATUS = "PLAN_VALIDATION_STATUS";

	public static final String PLAN_VALIDATION_ERROR = "PLAN_VALIDATION_ERROR";

	public static final String PLAN_REPAIR_COUNT = "PLAN_REPAIR_COUNT";

	// Node KEY
	public static final String PLANNER_NODE = "PLANNER_NODE";

	public static final String PLAN_EXECUTOR_NODE = "PLAN_EXECUTOR_NODE";

	public static final String INTENT_RECOGNITION_NODE = "INTENT_RECOGNITION_NODE";

	public static final String EVIDENCE_RECALL_NODE = "EVIDENCE_RECALL_NODE";

	public static final String QUERY_ENHANCE_NODE = "QUERY_ENHANCE_NODE";

	public static final String FEASIBILITY_ASSESSMENT_NODE = "FEASIBILITY_ASSESSMENT_NODE";

	public static final String REPORT_GENERATOR_NODE = "REPORT_GENERATOR_NODE";

	public static final String SCHEMA_RECALL_NODE = "SCHEMA_RECALL_NODE";

	public static final String TABLE_RELATION_NODE = "TABLE_RELATION_NODE";

	public static final String SQL_GENERATE_NODE = "SQL_GENERATE_NODE";

	public static final String SQL_EXECUTE_NODE = "SQL_EXECUTE_NODE";

	public static final String SEMANTIC_CONSISTENCY_NODE = "SEMANTIC_CONSISTENCY_NODE";

	public static final String SQL_GUARD_NODE = "SQL_GUARD_NODE";

	public static final String HUMAN_FEEDBACK_NODE = "HUMAN_FEEDBACK_NODE";

	/**
	 * 走不下去时说明原因并结束这一轮（docs/specs/2026-12-30-turn-context-and-stop-explain-spec.md 第 4.3
	 * 节）
	 */
	public static final String STOP_EXPLAIN_NODE = "STOP_EXPLAIN_NODE";

	/** 只问上一轮的结果时，用那一轮保存的结果直接回答（docs/specs/2026-12-30-follow-up-reuse-v2-spec.md） */
	public static final String RESULT_ANSWER_NODE = "RESULT_ANSWER_NODE";

	/**
	 * 为什么走不下去，{@code Map}：{node, reason, detail}。由发现问题的节点写入；只在 dispatcher 里判断的情况由
	 * {@code StopReasons#resolve} 根据状态推断
	 */
	public static final String STOP_REASON = "STOP_REASON";

	/**
	 * 这一轮召回到的知识，{@code List<Map>}：业务知识 {kind, id, name}，智能体知识 {kind, type, id, name,
	 * chunkId}。只存能找回知识的标识，不存正文
	 */
	public static final String EVIDENCE_ITEMS = "EVIDENCE_ITEMS";

	// Keys related to Python code execution
	public static final String PYTHON_GENERATE_NODE = "PYTHON_GENERATE_NODE";

	public static final String PYTHON_EXECUTE_NODE = "PYTHON_EXECUTE_NODE";

	public static final String PYTHON_ANALYZE_NODE = "PYTHON_ANALYZE_NODE";

	public static final String SQL_RESULT_LIST_MEMORY = "SQL_RESULT_LIST_MEMORY";

	public static final String PYTHON_IS_SUCCESS = "PYTHON_IS_SUCCESS";

	public static final String PYTHON_TRIES_COUNT = "PYTHON_TRIES_COUNT";

	// 标记是否进入Python执行失败的降级模式（超过最大重试次数后触发）
	public static final String PYTHON_FALLBACK_MODE = "PYTHON_FALLBACK_MODE";

	// If code execution succeeds, output code running result; if fails, output error
	// information
	public static final String PYTHON_EXECUTE_NODE_OUTPUT = "PYTHON_EXECUTE_NODE_OUTPUT";

	public static final String PYTHON_GENERATE_NODE_OUTPUT = "PYTHON_GENERATE_NODE_OUTPUT";

	public static final String PYTHON_ANALYSIS_NODE_OUTPUT = "PYTHON_ANALYSIS_NODE_OUTPUT";

	// nl2sql接口预留相关
	public static final String IS_ONLY_NL2SQL = "IS_ONLY_NL2SQL";

	// 人类复核相关
	public static final String HUMAN_REVIEW_ENABLED = "HUMAN_REVIEW_ENABLED";

	// Human feedback data payload
	public static final String HUMAN_FEEDBACK_DATA = "HUMAN_FEEDBACK_DATA";

	/**
	 * 用户在运行中暂停后补充的提示，{@code List<Map>}，每条 {seq, text, atNode, time}，按时间先后排列。
	 */
	public static final String USER_STEERING = "USER_STEERING";

	/**
	 * 会话里已完成轮次的索引，{@code List<Map>}，每项 {turnNo, turnId, reusable,
	 * reason}，按轮次号排序。只给代码判断能不能复用，不进 prompt（spec 6.2）
	 */
	public static final String FOLLOW_UP_TURNS = "FOLLOW_UP_TURNS";

	/** 请求带了 forceNew（"完整重新分析"）：不判断追问，ROUTE 里记 userForced */
	public static final String FOLLOW_UP_FORCED = "FOLLOW_UP_FORCED";

	/** 追问路线，{@code FollowUpDecision}；会话里还没有已完成的轮次、也不是 forceNew 时不写（spec 6.4） */
	public static final String FOLLOW_UP_DECISION = "FOLLOW_UP_DECISION";

	/**
	 * 复用时给规划和 SQL 生成的说明：依据的轮次、变化、那一轮的计划和 SQL（spec 6.5）。不复用时为空字符串
	 */
	public static final String FOLLOW_UP_BASE = "FOLLOW_UP_BASE";

	/** 复用的轮次里，SQL 生成节点发现沿用的表不够：SQL_GENERATE_OUTPUT 写这个标记，分发器据此回到表召回（spec 6.6） */
	public static final String SCHEMA_INSUFFICIENT_MARKER = "__SCHEMA_INSUFFICIENT__";

	/** 复用上一轮选表的节点，不调模型 */
	public static final String TURN_REUSE_NODE = "TURN_REUSE_NODE";

	// StreamEvent 常量
	public static final String STREAM_EVENT_COMPLETE = "complete";

	public static final String STREAM_EVENT_ERROR = "error";

}
