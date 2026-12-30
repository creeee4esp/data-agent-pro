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

import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 追问路线规则（spec 6.4）。模型只描述变化，走哪条路线由这里决定，按顺序匹配：
 *
 * <ol>
 * <li>R-NEW：没有 follow_up、based_on_turn 为空或不在轮次索引里、changes 含 NEW_TOPIC 或非法类型 →
 * NEW，完整流程</li>
 * <li>R-RESULT：about_previous_result → ABOUT_RESULT；那一轮有保存的结果时用结果直接回答（RESULT），否则按
 * R-REFINE 处理</li>
 * <li>R-EXTEND：needs_new_data → EXTEND，重新找表，沿用那一轮的知识</li>
 * <li>R-REFINE：其余（包括 changes 为空的"再算一遍"）→ REFINE，沿用那一轮的表和知识；那一轮不能复用、或者影子模式时，走完整流程</li>
 * </ol>
 */
public final class FollowUpRouter {

	public static final String NEW_TOPIC = "NEW_TOPIC";

	public static final Set<String> CHANGE_TYPES = Set.of("ADD_FILTER", "REMOVE_FILTER", "CHANGE_TIME", "ADD_COMPARE",
			"CHANGE_DIMENSION", "ADD_METRIC", "CHANGE_METRIC", "CHANGE_SORT_LIMIT", NEW_TOPIC);

	private FollowUpRouter() {
	}

	/**
	 * @param followUp 模型输出的 follow_up，可以为 null
	 * @param turns 轮次索引（状态 key FOLLOW_UP_TURNS），每项 {turnNo, turnId, reusable, reason}
	 * @param forced 请求带了 forceNew
	 * @param reuseEnabled 是否真的复用（follow-up.reuse-enabled）
	 * @return 路线；会话里还没有已完成的轮次、也不是 forceNew 时返回 null（不需要判断，也不记录）
	 */
	public static FollowUpDecision decide(QueryEnhanceOutputDTO.FollowUp followUp, List<Map<String, Object>> turns,
			boolean forced, boolean reuseEnabled) {
		if (forced) {
			FollowUpDecision decision = newTopic();
			decision.setUserForced(true);
			return decision;
		}
		if (turns == null || turns.isEmpty()) {
			return null;
		}
		if (followUp == null || followUp.getBasedOnTurn() == null) {
			return newTopic();
		}
		Map<String, Object> base = findTurn(turns, followUp.getBasedOnTurn());
		List<Map<String, String>> changes = changes(followUp.getChanges());
		if (base == null || changes == null || changes.stream().anyMatch(c -> NEW_TOPIC.equals(c.get("type")))) {
			return newTopic();
		}
		FollowUpDecision decision = new FollowUpDecision();
		decision.setBasedOnTurn(followUp.getBasedOnTurn());
		decision.setParentTurnId(Objects.toString(base.get("turnId"), null));
		decision.setChanges(changes);
		decision.setNeedsNewData(Boolean.TRUE.equals(followUp.getNeedsNewData()));
		decision.setAboutPreviousResult(Boolean.TRUE.equals(followUp.getAboutPreviousResult()));
		if (decision.isAboutPreviousResult()) {
			decision.setRule("R-RESULT");
			decision.setType("ABOUT_RESULT");
			if (reuseEnabled && Boolean.TRUE.equals(base.get("hasResult"))) {
				// 用那一轮保存的结果直接回答；回答不了时 ResultAnswerNode 再按修改处理
				decision.setExecuted(FollowUpDecision.EXECUTED_RESULT);
			}
			else {
				refineOrFull(decision, base, followUp.getBasedOnTurn(), reuseEnabled);
			}
		}
		else if (decision.isNeedsNewData()) {
			decision.setRule("R-EXTEND");
			decision.setType("EXTEND");
			decision.setExecuted(FollowUpDecision.EXECUTED_FULL);
		}
		else {
			decision.setRule("R-REFINE");
			decision.setType("REFINE");
			refineOrFull(decision, base, followUp.getBasedOnTurn(), reuseEnabled);
		}
		return decision;
	}

	/** 沿用那一轮的表；那一轮不能复用、或者影子模式时走完整流程 */
	public static void refineOrFull(FollowUpDecision decision, Map<String, Object> base, Integer basedOnTurn,
			boolean reuseEnabled) {
		decision.setExecuted(reuseEnabled ? FollowUpDecision.EXECUTED_REUSE : FollowUpDecision.EXECUTED_FULL);
		if (reuseEnabled && !Boolean.TRUE.equals(base.get("reusable"))) {
			// 那一轮的产物不够复用（没有选表或 SQL、太旧）：走完整流程，记下原因
			decision.setExecuted(FollowUpDecision.EXECUTED_FULL);
			decision.setFallback("第 " + basedOnTurn + " 轮不能复用：" + base.get("reason"));
		}
	}

	/** 轮次索引里的那一轮，找不到时为 null */
	public static Map<String, Object> findTurn(List<Map<String, Object>> turns, Integer turnNo) {
		if (turns == null || turnNo == null) {
			return null;
		}
		for (Map<String, Object> turn : turns) {
			if (turn.get("turnNo") instanceof Number number && number.intValue() == turnNo) {
				return turn;
			}
		}
		return null;
	}

	private static FollowUpDecision newTopic() {
		FollowUpDecision decision = new FollowUpDecision();
		decision.setRule("R-NEW");
		decision.setType("NEW");
		decision.setExecuted(FollowUpDecision.EXECUTED_FULL);
		return decision;
	}

	/** 变化列表；出现列表之外的类型时返回 null，按 based_on_turn = null 处理 */
	private static List<Map<String, String>> changes(List<QueryEnhanceOutputDTO.Change> raw) {
		List<Map<String, String>> changes = new ArrayList<>();
		if (raw == null) {
			return changes;
		}
		for (QueryEnhanceOutputDTO.Change change : raw) {
			if (change == null || change.getType() == null || !CHANGE_TYPES.contains(change.getType().trim())) {
				return null;
			}
			Map<String, String> row = new LinkedHashMap<>();
			row.put("type", change.getType().trim());
			row.put("value", change.getValue());
			changes.add(row);
		}
		return changes;
	}

}
