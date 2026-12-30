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
package com.alibaba.cloud.ai.dataagent.service.followup;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一轮的追问路线（状态 key FOLLOW_UP_DECISION，spec 6.4）。由 {@link FollowUpRouter} 生成；复用失败、兜底时改
 * {@link #executed} 和 {@link #fallback}。
 */
@Data
@NoArgsConstructor
public class FollowUpDecision {

	public static final String EXECUTED_REUSE = "REUSE";

	public static final String EXECUTED_FULL = "FULL";

	/** 只问上一轮的结果：不重新查数，用那一轮保存的结果回答 */
	public static final String EXECUTED_RESULT = "RESULT";

	/** R-NEW、R-RESULT、R-EXTEND、R-REFINE */
	private String rule;

	/** NEW、REFINE、EXTEND、ABOUT_RESULT，写入 chat_turn.follow_up_type */
	private String type;

	/** 所依据的轮次号；NEW 时为 null */
	private Integer basedOnTurn;

	/** 所依据的轮次 ID，写入 chat_turn.parent_turn_id；NEW 时为 null */
	private String parentTurnId;

	/** 相对那一轮的变化，每个 {type, value} */
	private List<Map<String, String>> changes = new ArrayList<>();

	private boolean needsNewData;

	private boolean aboutPreviousResult;

	/** 实际怎么执行：REUSE 或 FULL */
	private String executed;

	/** 用户点了"完整重新分析"（forceNew） */
	private boolean userForced;

	/** 复用时沿用了哪些产物，例如 SCHEMA、SQL#1（阶段 T5 写入） */
	private List<String> reused = new ArrayList<>();

	/** 复用时跳过的节点（阶段 T5 写入） */
	private List<String> skippedNodes = new ArrayList<>();

	/** 改走完整流程的原因，例如"复用的表不够：缺少退款数据"；没有降级时为 null */
	private String fallback;

	@JsonIgnore
	public boolean isReuse() {
		return EXECUTED_REUSE.equals(executed);
	}

	/** ROUTE 产物的 payload（spec 4.3）。轮次类型和依据的轮次只存在 chat_turn 里，这里不重复 */
	public Map<String, Object> toRoutePayload() {
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("changes", changes);
		payload.put("needsNewData", needsNewData);
		payload.put("aboutPreviousResult", aboutPreviousResult);
		payload.put("rule", rule);
		payload.put("executed", executed);
		payload.put("reused", reused);
		payload.put("skippedNodes", skippedNodes);
		payload.put("userForced", userForced);
		payload.put("fallback", fallback);
		return payload;
	}

}
