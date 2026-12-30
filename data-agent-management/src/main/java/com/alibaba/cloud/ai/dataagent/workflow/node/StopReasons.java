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
package com.alibaba.cloud.ai.dataagent.workflow.node;

import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.graph.OverAllState;
import org.apache.commons.lang3.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;

/**
 * 走不下去的原因（docs/specs/2026-12-30-turn-context-and-stop-explain-spec.md 第 4.3 节）。
 * <p>
 * 发现问题的节点用 {@link #of} 写 {@code STOP_REASON}；只在 dispatcher 里判断的情况（计划修复次数用完、选表没有输出等）
 * dispatcher 不能写状态，由 {@link #resolve} 根据状态推断。
 */
public final class StopReasons {

	public static final String NO_RELEVANT_TABLE = "NO_RELEVANT_TABLE";

	public static final String TABLE_SELECTION_FAILED = "TABLE_SELECTION_FAILED";

	public static final String QUERY_UNDERSTANDING_FAILED = "QUERY_UNDERSTANDING_FAILED";

	public static final String PLAN_REPAIR_EXHAUSTED = "PLAN_REPAIR_EXHAUSTED";

	public static final String SQL_RETRY_EXHAUSTED = "SQL_RETRY_EXHAUSTED";

	public static final String SQL_RETRY_UNCHANGED = "SQL_RETRY_UNCHANGED";

	public static final String PYTHON_RETRY_EXHAUSTED = "PYTHON_RETRY_EXHAUSTED";

	public static final String UNKNOWN = "UNKNOWN";

	static final int DETAIL_MAX_CHARS = 1000;

	private static final Map<String, String> LABELS = Map.of(NO_RELEVANT_TABLE, "没有找到和问题相关的数据表", TABLE_SELECTION_FAILED,
			"没能从候选表中选出可用的数据表", QUERY_UNDERSTANDING_FAILED, "没能理解这个问题", PLAN_REPAIR_EXHAUSTED, "多次尝试都没能制定出可执行的分析计划",
			SQL_RETRY_EXHAUSTED, "多次尝试都没能写出能正确执行的查询", SQL_RETRY_UNCHANGED, "查询执行出错，修复后的查询和出错的查询相同",
			PYTHON_RETRY_EXHAUSTED, "多次尝试都没能完成计算", UNKNOWN, "处理过程中出现了问题");

	private StopReasons() {
	}

	/** 写进 STOP_REASON 的值；detail 超过 1000 字截断 */
	public static Map<String, Object> of(String node, String reason, String detail) {
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("node", node);
		value.put("reason", reason);
		value.put("detail", StringUtils.abbreviate(StringUtils.defaultString(detail).strip(), DETAIL_MAX_CHARS));
		return value;
	}

	/** 原因代码对应的中文说明，用于提示词和兜底回复 */
	public static String label(String reason) {
		return LABELS.getOrDefault(reason, LABELS.get(UNKNOWN));
	}

	private static final Map<String, String> STAGES = Map.of(QUERY_ENHANCE_NODE, "理解问题", SCHEMA_RECALL_NODE, "查找数据表",
			TABLE_RELATION_NODE, "选择数据表", PLAN_EXECUTOR_NODE, "制定分析计划", SQL_GENERATE_NODE, "生成查询", PYTHON_EXECUTE_NODE,
			"执行计算");

	/** 卡在哪一步，给模型和用户看的说法 */
	public static String stage(String node) {
		return STAGES.getOrDefault(node, "处理问题");
	}

	/** 一个解析好的原因 */
	public record Resolved(String node, String reason, String detail) {
	}

	/**
	 * 先用节点写的 STOP_REASON；没有时按流程从后往前推断：Python 失败、计划校验失败、SQL 生成失败、选表没有结果、问题改写失败。
	 */
	public static Resolved resolve(OverAllState state) {
		Map<?, ?> written = StateUtil.getObjectValue(state, STOP_REASON, Map.class, (Map<?, ?>) null);
		if (written != null && written.get("reason") != null) {
			return new Resolved(text(written.get("node")), written.get("reason").toString(),
					text(written.get("detail")));
		}
		if (Boolean.FALSE.equals(state.value(PYTHON_IS_SUCCESS).orElse(null))) {
			return new Resolved(PYTHON_EXECUTE_NODE, PYTHON_RETRY_EXHAUSTED,
					limit(StateUtil.getStringValue(state, PYTHON_EXECUTE_NODE_OUTPUT, "")));
		}
		if (Boolean.FALSE.equals(state.value(PLAN_VALIDATION_STATUS).orElse(null))) {
			return new Resolved(PLAN_EXECUTOR_NODE, PLAN_REPAIR_EXHAUSTED,
					limit(StateUtil.getStringValue(state, PLAN_VALIDATION_ERROR, "")));
		}
		if (state.value(SQL_GENERATE_COUNT).isPresent()) {
			return new Resolved(SQL_GENERATE_NODE, SQL_RETRY_EXHAUSTED, "");
		}
		QueryEnhanceOutputDTO query = StateUtil.getObjectValue(state, QUERY_ENHANCE_NODE_OUTPUT,
				QueryEnhanceOutputDTO.class, (QueryEnhanceOutputDTO) null);
		if (query == null || StringUtils.isBlank(query.getCanonicalQuery())) {
			return new Resolved(QUERY_ENHANCE_NODE, QUERY_UNDERSTANDING_FAILED, "");
		}
		if (state.value(TABLE_RELATION_OUTPUT).isEmpty()) {
			return new Resolved(TABLE_RELATION_NODE, TABLE_SELECTION_FAILED,
					limit(StateUtil.getStringValue(state, TABLE_RELATION_EXCEPTION_OUTPUT, "")));
		}
		return new Resolved("", UNKNOWN, "");
	}

	private static String text(Object value) {
		return value == null ? "" : value.toString();
	}

	private static String limit(String detail) {
		return StringUtils.abbreviate(StringUtils.defaultString(detail).strip(), DETAIL_MAX_CHARS);
	}

}
