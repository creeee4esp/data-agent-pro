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

import com.alibaba.cloud.ai.dataagent.service.graph.StepRecord;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.EVIDENCE_RECALL_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.INTENT_RECOGNITION_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLAN_CURRENT_STEP;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLAN_EXECUTOR_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.QUERY_ENHANCE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_EXECUTE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GUARD_NODE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RewindPlannerTest {

	private static Checkpoint cp(String nextNode, Integer planStep) {
		Map<String, Object> state = new HashMap<>();
		if (planStep != null) {
			state.put(PLAN_CURRENT_STEP, planStep);
		}
		return Checkpoint.builder().nodeId("prev").nextNodeId(nextNode).state(state).build();
	}

	private static List<String> nodes(List<RewindCandidate> candidates) {
		return candidates.stream().map(RewindCandidate::getNodeId).collect(Collectors.toList());
	}

	/** 两步计划：第 1 步 SQL 重试过一次，第 2 步 SQL 正在生成时被打断 */
	private static List<Checkpoint> twoStepChain() {
		return new ArrayList<>(Arrays.asList(cp(INTENT_RECOGNITION_NODE, null), // 0
				cp(EVIDENCE_RECALL_NODE, null), // 1
				cp(QUERY_ENHANCE_NODE, null), // 2
				cp(PLANNER_NODE, null), // 3
				cp(PLAN_EXECUTOR_NODE, 1), // 4
				cp(SQL_GENERATE_NODE, 1), // 5
				cp(SQL_GUARD_NODE, 1), // 6
				cp(SQL_GENERATE_NODE, 1), // 7 重试
				cp(SQL_GUARD_NODE, 1), // 8
				cp(SQL_EXECUTE_NODE, 1), // 9
				cp(PLAN_EXECUTOR_NODE, 2), // 10
				cp(SQL_GENERATE_NODE, 2))); // 11 被打断
	}

	private static List<StepRecord> twoStepSteps() {
		return Arrays.asList(new StepRecord("IntentRecognitionNode-1", "IntentRecognitionNode"),
				new StepRecord("QueryEnhanceNode-2", "QueryEnhanceNode"),
				new StepRecord("PlannerNode-3", "PlannerNode"), new StepRecord("SqlGenerateNode-4", "SqlGenerateNode"),
				new StepRecord("SqlGenerateNode-5", "SqlGenerateNode"),
				new StepRecord("SqlExecuteNode-6", "SqlExecuteNode"),
				new StepRecord("SqlGenerateNode-7", "SqlGenerateNode"));
	}

	@Test
	void candidates_onlySteerableNodes_dedupedByPlanStep_chronological_currentLast() {
		List<RewindCandidate> candidates = RewindPlanner.plan(twoStepChain(), "SqlGenerateNode-7", twoStepSteps());

		assertEquals(Arrays.asList(EVIDENCE_RECALL_NODE, QUERY_ENHANCE_NODE, PLANNER_NODE, SQL_GENERATE_NODE,
				SQL_GENERATE_NODE), nodes(candidates));
		assertEquals(Arrays.asList("C1", "C2", "C3", "C4", "C5"),
				candidates.stream().map(RewindCandidate::getId).collect(Collectors.toList()));
		RewindCandidate step1Sql = candidates.get(3);
		assertEquals(1, step1Sql.getPlanStep());
		assertEquals(7, step1Sql.getCheckpointIndex(), "keeps the latest attempt of step 1's SQL");
		assertEquals("第 1 步：生成 SQL", step1Sql.getLabel());
		RewindCandidate current = candidates.get(4);
		assertTrue(current.isCurrent());
		assertEquals(11, current.getCheckpointIndex());
		assertTrue(current.getLabel().contains("当前步骤"));
		assertEquals(1, candidates.stream().filter(RewindCandidate::isCurrent).count());
	}

	@Test
	void dropFromStep_alignsToTheKthExecutionOfTheNode() {
		List<RewindCandidate> candidates = RewindPlanner.plan(twoStepChain(), "SqlGenerateNode-7", twoStepSteps());

		// 步骤记录里没有证据召回，回退到那里时前端不删步骤
		assertNull(candidates.get(0).getDropFromStepId());
		assertEquals("QueryEnhanceNode-2", candidates.get(1).getDropFromStepId());
		assertEquals("PlannerNode-3", candidates.get(2).getDropFromStepId());
		// 第 1 步 SQL 的最近一次是 SQL_GENERATE 的第 2 次执行
		assertEquals("SqlGenerateNode-5", candidates.get(3).getDropFromStepId());
		assertEquals("SqlGenerateNode-7", candidates.get(4).getDropFromStepId());
	}

	@Test
	void resetsPlan_onlyAtOrBeforeTheLastPlannerRun() {
		List<RewindCandidate> candidates = RewindPlanner.plan(twoStepChain(), null, twoStepSteps());

		assertTrue(candidates.get(0).isResetsPlan());
		assertTrue(candidates.get(1).isResetsPlan());
		assertTrue(candidates.get(2).isResetsPlan());
		assertFalse(candidates.get(3).isResetsPlan());
		assertFalse(candidates.get(4).isResetsPlan());
	}

	@Test
	void interruptedAtNonSteerableNode_isStillTheLastCandidate() {
		List<Checkpoint> chain = new ArrayList<>(Arrays.asList(cp(QUERY_ENHANCE_NODE, null), cp(PLANNER_NODE, null),
				cp(PLAN_EXECUTOR_NODE, 1), cp(SQL_GENERATE_NODE, 1), cp(SQL_GUARD_NODE, 1)));

		List<RewindCandidate> candidates = RewindPlanner.plan(chain, null, Collections.emptyList());

		assertEquals(Arrays.asList(QUERY_ENHANCE_NODE, PLANNER_NODE, SQL_GENERATE_NODE, SQL_GUARD_NODE),
				nodes(candidates));
		assertTrue(candidates.get(3).isCurrent());
		assertNull(candidates.get(3).getDropFromStepId());
	}

	@Test
	void interruptedAtItsOnlyOccurrence_mergesWithCurrent() {
		List<Checkpoint> chain = new ArrayList<>(Arrays.asList(cp(QUERY_ENHANCE_NODE, null), cp(PLANNER_NODE, null)));

		List<RewindCandidate> candidates = RewindPlanner.plan(chain, "PlannerNode-2", Collections.emptyList());

		assertEquals(Arrays.asList(QUERY_ENHANCE_NODE, PLANNER_NODE), nodes(candidates));
		assertTrue(candidates.get(1).isCurrent());
		assertTrue(candidates.get(1).isResetsPlan(), "interrupted planner must drop its partial plan");
	}

	@Test
	void stepFor_fewerStepsThanRuns_usesLastStepOfThatNode() {
		List<StepRecord> steps = Arrays.asList(new StepRecord("SqlGenerateNode-4", "SqlGenerateNode"));

		assertEquals("SqlGenerateNode-4", RewindPlanner.stepFor(steps, SQL_GENERATE_NODE, 2));
		assertNull(RewindPlanner.stepFor(steps, PLANNER_NODE, 1));
	}

	@Test
	void emptyChain_hasNoCandidates() {
		assertTrue(RewindPlanner.plan(Collections.emptyList(), null, null).isEmpty());
	}

}
