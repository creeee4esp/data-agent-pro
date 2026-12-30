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

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.EVIDENCE_RECALL_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.FEASIBILITY_ASSESSMENT_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PYTHON_ANALYZE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PYTHON_GENERATE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.QUERY_ENHANCE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.REPORT_GENERATOR_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.RESULT_ANSWER_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SEMANTIC_CONSISTENCY_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.TABLE_RELATION_NODE;

/**
 * 回退相关的节点信息：哪些节点会读用户提示（可以作为回退目标）、给人看的名字、给路由看的职责说明。
 */
public final class NodeNames {

	/** 会读 USER_STEERING 的节点。不读提示的节点回到那里重跑，结果不会因为提示而变化，所以不作为回退目标。 */
	public static final Set<String> STEERABLE = Collections
		.unmodifiableSet(new HashSet<>(Arrays.asList(EVIDENCE_RECALL_NODE, QUERY_ENHANCE_NODE, TABLE_RELATION_NODE,
				FEASIBILITY_ASSESSMENT_NODE, PLANNER_NODE, SQL_GENERATE_NODE, SEMANTIC_CONSISTENCY_NODE,
				PYTHON_GENERATE_NODE, PYTHON_ANALYZE_NODE, REPORT_GENERATOR_NODE, RESULT_ANSWER_NODE)));

	/** 每个计划步骤都会跑一次的节点：同一节点按计划步骤区分 */
	public static final Set<String> PER_PLAN_STEP = Collections.unmodifiableSet(new HashSet<>(
			Arrays.asList(SQL_GENERATE_NODE, SEMANTIC_CONSISTENCY_NODE, PYTHON_GENERATE_NODE, PYTHON_ANALYZE_NODE)));

	private static final Map<String, String> LABELS = new HashMap<>();

	private static final Map<String, String> RESPONSIBILITIES = new HashMap<>();

	static {
		LABELS.put(EVIDENCE_RECALL_NODE, "查找业务知识");
		LABELS.put(QUERY_ENHANCE_NODE, "理解问题");
		LABELS.put(TABLE_RELATION_NODE, "选择数据表");
		LABELS.put(FEASIBILITY_ASSESSMENT_NODE, "可行性评估");
		LABELS.put(PLANNER_NODE, "制定计划");
		LABELS.put(SQL_GENERATE_NODE, "生成 SQL");
		LABELS.put(SEMANTIC_CONSISTENCY_NODE, "SQL 语义校验");
		LABELS.put(PYTHON_GENERATE_NODE, "生成 Python 代码");
		LABELS.put(PYTHON_ANALYZE_NODE, "分析代码运行结果");
		LABELS.put(REPORT_GENERATOR_NODE, "生成报告");
		LABELS.put(RESULT_ANSWER_NODE, "根据之前的结果回答");
		RESPONSIBILITIES.put(RESULT_ANSWER_NODE, "用之前某一轮保存的查询结果直接回答追问，不重新查数；只改回答的方式或重点时从这里重来");

		RESPONSIBILITIES.put(EVIDENCE_RECALL_NODE,
				"按用户问题查找业务知识和智能体知识（指标口径、名词解释、问答）。用户补充了新的业务名词、要求按某条知识的口径、或者之前找到的知识不对时从这里重来");
		RESPONSIBILITIES.put(TABLE_RELATION_NODE, "从召回的候选表里选出这次要用的表和列。用户指定或排除某张表、说明某列的含义、指出该用哪张表时从这里重来");
		RESPONSIBILITIES.put(QUERY_ENHANCE_NODE,
				"把用户问题改写成规范化问题和扩展问题。它决定了后续选哪些表、计划怎么定、指标口径怎么理解；改口径、改时间范围、换数据对象、换表都要从这里重来");
		RESPONSIBILITIES.put(FEASIBILITY_ASSESSMENT_NODE, "根据规范化问题和召回的表判断这是不是可以用数据回答的分析需求");
		RESPONSIBILITIES.put(PLANNER_NODE, "根据规范化问题和表结构制定分步执行计划（每一步是 SQL、Python 还是报告）；增减步骤、调整步骤顺序或分析思路要从这里重来");
		RESPONSIBILITIES.put(SQL_GENERATE_NODE, "按当前计划步骤的要求写 SQL；只改这一步 SQL 的写法（过滤条件、分组、排序、字段）时从这里重来");
		RESPONSIBILITIES.put(SEMANTIC_CONSISTENCY_NODE, "检查当前这一步的 SQL 是否符合问题和计划，不符合会打回重写 SQL");
		RESPONSIBILITIES.put(PYTHON_GENERATE_NODE, "按当前计划步骤写 Python 代码处理 SQL 结果（计算、统计、画图）；只改这段代码怎么算、怎么画时从这里重来");
		RESPONSIBILITIES.put(PYTHON_ANALYZE_NODE, "解读 Python 运行结果，写成这一步的分析结论");
		RESPONSIBILITIES.put(REPORT_GENERATOR_NODE, "汇总各步骤结果生成最终报告；只改报告的结构、措辞、语言、重点时从这里重来");
	}

	private NodeNames() {
	}

	/** 节点 id 转成流式输出里用的类名：SQL_GENERATE_NODE → SqlGenerateNode */
	public static String className(String nodeId) {
		StringBuilder sb = new StringBuilder();
		for (String part : nodeId.toLowerCase(Locale.ROOT).split("_")) {
			if (!part.isEmpty()) {
				sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
			}
		}
		return sb.toString();
	}

	public static String label(String nodeId) {
		return LABELS.getOrDefault(nodeId, nodeId);
	}

	public static String responsibility(String nodeId) {
		return RESPONSIBILITIES.getOrDefault(nodeId, "");
	}

}
