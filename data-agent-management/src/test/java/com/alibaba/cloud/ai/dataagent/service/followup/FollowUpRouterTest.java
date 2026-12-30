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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FollowUpRouter}：每条规则，以及模型输出不合法时的处理（spec 6.4）。
 */
class FollowUpRouterTest {

	private static final List<Map<String, Object>> CANDIDATES = List.of(
			Map.of("turnNo", 1, "turnId", "turn-1", "reusable", true),
			Map.of("turnNo", 3, "turnId", "turn-3", "reusable", true));

	private static QueryEnhanceOutputDTO.FollowUp followUp(Integer basedOn, String... changeTypes) {
		QueryEnhanceOutputDTO.FollowUp followUp = new QueryEnhanceOutputDTO.FollowUp();
		followUp.setBasedOnTurn(basedOn);
		List<QueryEnhanceOutputDTO.Change> changes = new ArrayList<>();
		for (String type : changeTypes) {
			QueryEnhanceOutputDTO.Change change = new QueryEnhanceOutputDTO.Change();
			change.setType(type);
			change.setValue("v-" + type);
			changes.add(change);
		}
		followUp.setChanges(changes);
		return followUp;
	}

	private static void assertNew(FollowUpDecision decision) {
		assertEquals("R-NEW", decision.getRule());
		assertEquals("NEW", decision.getType());
		assertEquals(FollowUpDecision.EXECUTED_FULL, decision.getExecuted());
		assertNull(decision.getParentTurnId());
	}

	@Test
	void noCandidates_noDecision() {
		assertNull(FollowUpRouter.decide(followUp(1, "ADD_FILTER"), List.of(), false, true));
		assertNull(FollowUpRouter.decide(null, null, false, true));
	}

	@Test
	void forceNew_isNewAndUserForced_evenWithoutCandidates() {
		FollowUpDecision decision = FollowUpRouter.decide(followUp(1, "ADD_FILTER"), List.of(), true, true);

		assertNew(decision);
		assertTrue(decision.isUserForced());
	}

	@Test
	void ruleNew_missingFollowUpOrBase() {
		assertNew(FollowUpRouter.decide(null, CANDIDATES, false, true));
		assertNew(FollowUpRouter.decide(followUp(null, "ADD_FILTER"), CANDIDATES, false, true));
	}

	@Test
	void ruleNew_newTopic() {
		assertNew(FollowUpRouter.decide(followUp(1, "ADD_FILTER", "NEW_TOPIC"), CANDIDATES, false, true));
	}

	@Test
	void invalidOutput_isTreatedAsNoBase() {
		// 不在候选里的轮次号
		assertNew(FollowUpRouter.decide(followUp(2, "ADD_FILTER"), CANDIDATES, false, true));
		// 列表之外的变化类型
		assertNew(FollowUpRouter.decide(followUp(1, "ADD_FILTER", "DROP_TABLE"), CANDIDATES, false, true));
		assertNew(FollowUpRouter.decide(followUp(1, (String) null), CANDIDATES, false, true));
	}

	@Test
	void ruleResult_aboutPreviousResult_winsOverNeedsNewData() {
		QueryEnhanceOutputDTO.FollowUp followUp = followUp(3);
		followUp.setAboutPreviousResult(true);
		followUp.setNeedsNewData(true);

		FollowUpDecision decision = FollowUpRouter.decide(followUp, CANDIDATES, false, true);

		assertEquals("R-RESULT", decision.getRule());
		assertEquals("ABOUT_RESULT", decision.getType());
		// 那一轮没有保存的结果：按修改处理，沿用表
		assertEquals(FollowUpDecision.EXECUTED_REUSE, decision.getExecuted());
		assertEquals("turn-3", decision.getParentTurnId());
	}

	@Test
	void ruleResult_answersFromSavedRowsWhenTheTurnHasThem() {
		QueryEnhanceOutputDTO.FollowUp followUp = followUp(1);
		followUp.setAboutPreviousResult(true);
		List<Map<String, Object>> turns = List
			.of(Map.of("turnNo", 1, "turnId", "turn-1", "reusable", true, "hasResult", true));

		assertEquals(FollowUpDecision.EXECUTED_RESULT,
				FollowUpRouter.decide(followUp, turns, false, true).getExecuted());
		// 影子模式不直接回答
		assertEquals(FollowUpDecision.EXECUTED_FULL,
				FollowUpRouter.decide(followUp, turns, false, false).getExecuted());
	}

	@Test
	void ruleExtend_needsNewData() {
		QueryEnhanceOutputDTO.FollowUp followUp = followUp(1, "ADD_METRIC");
		followUp.setNeedsNewData(true);

		FollowUpDecision decision = FollowUpRouter.decide(followUp, CANDIDATES, false, true);

		assertEquals("R-EXTEND", decision.getRule());
		assertEquals("EXTEND", decision.getType());
		assertEquals(FollowUpDecision.EXECUTED_FULL, decision.getExecuted());
		assertTrue(decision.isNeedsNewData());
	}

	@Test
	void ruleRefine_reuses_andKeepsTheChanges() {
		FollowUpDecision decision = FollowUpRouter.decide(followUp(1, " ADD_FILTER ", "CHANGE_TIME"), CANDIDATES, false,
				true);

		assertEquals("R-REFINE", decision.getRule());
		assertEquals("REFINE", decision.getType());
		assertEquals(FollowUpDecision.EXECUTED_REUSE, decision.getExecuted());
		assertEquals(1, decision.getBasedOnTurn());
		assertEquals("turn-1", decision.getParentTurnId());
		assertEquals(List.of(Map.of("type", "ADD_FILTER", "value", "v- ADD_FILTER "),
				Map.of("type", "CHANGE_TIME", "value", "v-CHANGE_TIME")), decision.getChanges());
		assertFalse(decision.isUserForced());
	}

	@Test
	void ruleRefine_withoutChanges_isStillRefine() {
		// "再算一遍"
		QueryEnhanceOutputDTO.FollowUp followUp = followUp(1);
		followUp.setChanges(null);

		assertEquals("R-REFINE", FollowUpRouter.decide(followUp, CANDIDATES, false, true).getRule());
	}

	@Test
	void shadowMode_recordsRefineButRunsFull() {
		FollowUpDecision decision = FollowUpRouter.decide(followUp(1, "ADD_FILTER"), CANDIDATES, false, false);

		assertEquals("REFINE", decision.getType());
		assertEquals(FollowUpDecision.EXECUTED_FULL, decision.getExecuted());
	}

	@Test
	void ruleRefine_baseTurnNotReusable_runsFullWithTheReason() {
		List<Map<String, Object>> turns = List
			.of(Map.of("turnNo", 2, "turnId", "turn-2", "reusable", false, "reason", "那一轮没有选表"));

		FollowUpDecision decision = FollowUpRouter.decide(followUp(2, "ADD_FILTER"), turns, false, true);

		assertEquals("R-REFINE", decision.getRule());
		assertEquals("turn-2", decision.getParentTurnId());
		assertEquals(FollowUpDecision.EXECUTED_FULL, decision.getExecuted());
		assertEquals("第 2 轮不能复用：那一轮没有选表", decision.getFallback());
	}

	@Test
	void routePayload_leavesTypeAndParentToChatTurn() {
		Map<String, Object> payload = FollowUpRouter.decide(followUp(1, "ADD_FILTER"), CANDIDATES, false, true)
			.toRoutePayload();

		assertEquals(List.of("changes", "needsNewData", "aboutPreviousResult", "rule", "executed", "reused",
				"skippedNodes", "userForced", "fallback"), List.copyOf(payload.keySet()));
	}

}
