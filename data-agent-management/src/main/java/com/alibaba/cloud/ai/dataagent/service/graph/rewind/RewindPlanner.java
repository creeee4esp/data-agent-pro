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
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLAN_CURRENT_STEP;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE;

/**
 * 从一次运行的 checkpoint 链算出可以回退到的位置（纯逻辑，没有 IO）。
 * <p>
 * 链是时间顺序的：{@code chain.get(i).getNextNodeId()} 是第 i 个 checkpoint 之后执行的节点。规则见
 * docs/specs/2026-12-22-rewind-router-spec.md 4.3、4.5。
 */
@Slf4j
public final class RewindPlanner {

	private RewindPlanner() {
	}

	/**
	 * @param chain 时间顺序的 checkpoint，最后一个是最新的（被打断的节点就是它的 nextNodeId）
	 * @param interruptedStepId 被打断节点已输出内容的 stepId，可空
	 * @param steps 前端时间线上的步骤，按出现顺序
	 * @return 候选，时间顺序，最后一个是"当前节点"（不回退）
	 */
	public static List<RewindCandidate> plan(List<Checkpoint> chain, String interruptedStepId, List<StepRecord> steps) {
		if (chain == null || chain.isEmpty()) {
			return Collections.emptyList();
		}
		int last = chain.size() - 1;
		int lastPlannerIndex = -1;
		Map<String, Integer> occurrences = new HashMap<>();
		// key（节点 + 计划步骤）→ 最近一次出现的下标与它是第几次出现
		Map<String, int[]> latest = new LinkedHashMap<>();
		for (int i = 0; i <= last; i++) {
			String node = chain.get(i).getNextNodeId();
			if (node == null) {
				continue;
			}
			int occurrence = occurrences.merge(node, 1, Integer::sum);
			if (PLANNER_NODE.equals(node)) {
				lastPlannerIndex = i;
			}
			if (NodeNames.STEERABLE.contains(node) || i == last) {
				String key = key(node, planStep(chain.get(i)));
				latest.remove(key);
				latest.put(key, new int[] { i, occurrence });
			}
		}
		List<int[]> ordered = new ArrayList<>(latest.values());
		ordered.sort((a, b) -> Integer.compare(a[0], b[0]));

		List<RewindCandidate> candidates = new ArrayList<>();
		for (int[] entry : ordered) {
			int index = entry[0];
			Checkpoint checkpoint = chain.get(index);
			String node = checkpoint.getNextNodeId();
			boolean current = index == last;
			Integer planStep = planStep(checkpoint);
			String label = (planStep != null ? "第 " + planStep + " 步：" : "") + NodeNames.label(node)
					+ (current ? "（当前步骤，不回退）" : "");
			String dropFrom = current ? interruptedStepId : stepFor(steps, node, entry[1]);
			candidates.add(RewindCandidate.builder()
				.id("C" + (candidates.size() + 1))
				.nodeId(node)
				.planStep(planStep)
				.checkpointIndex(index)
				.label(label)
				.dropFromStepId(dropFrom)
				.resetsPlan(lastPlannerIndex >= 0 && index <= lastPlannerIndex)
				.current(current)
				.build());
		}
		return candidates;
	}

	private static String key(String node, Integer planStep) {
		return node + "#" + (planStep == null ? "" : planStep);
	}

	private static Integer planStep(Checkpoint checkpoint) {
		if (!NodeNames.PER_PLAN_STEP.contains(checkpoint.getNextNodeId()) || checkpoint.getState() == null) {
			return null;
		}
		Object step = checkpoint.getState().get(PLAN_CURRENT_STEP);
		return step instanceof Number ? ((Number) step).intValue() : null;
	}

	/**
	 * 节点第 k 次执行对应时间线上的哪一步。同一节点连续执行时前端会合并成一步，步骤可能比执行次数少，这时取该节点的最后一步。
	 */
	static String stepFor(List<StepRecord> steps, String nodeId, int occurrence) {
		if (steps == null) {
			return null;
		}
		String className = NodeNames.className(nodeId);
		String lastMatch = null;
		int seen = 0;
		for (StepRecord step : steps) {
			if (Objects.equals(className, step.getNodeName())) {
				seen++;
				lastMatch = step.getStepId();
				if (seen == occurrence) {
					return lastMatch;
				}
			}
		}
		if (lastMatch != null) {
			log.warn("Node {} ran {} times but has only {} timeline steps; dropping from its last step", nodeId,
					occurrence, seen);
		}
		return lastMatch;
	}

}
