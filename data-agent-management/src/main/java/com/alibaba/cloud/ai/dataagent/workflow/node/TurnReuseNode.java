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

import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.service.followup.SchemaRebuilder;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;

/**
 * 追问复用（spec 6.5）：不调模型，按依据那一轮的 SCHEMA 产物里的表名重新生成选表状态，跳过表召回、选表和可行性评估，直接进入规划。
 * <p>
 * 那一轮的产物缺失、或者表已经取不到时不报错：把路线改为 FULL，由 TurnReuseDispatcher 送去完整流程。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TurnReuseNode implements NodeAction {

	static final List<String> SKIPPED_NODES = List.of(SCHEMA_RECALL_NODE, TABLE_RELATION_NODE,
			FEASIBILITY_ASSESSMENT_NODE);

	private static final int SQL_MAX_CHARS = 3000;

	private static final Map<String, String> CHANGE_LABELS = Map.of("ADD_FILTER", "增加条件", "REMOVE_FILTER", "撤销条件",
			"CHANGE_TIME", "改时间范围", "ADD_COMPARE", "增加对比", "CHANGE_DIMENSION", "改分组维度", "ADD_METRIC", "增加指标",
			"CHANGE_METRIC", "改指标或口径", "CHANGE_SORT_LIMIT", "改排序或条数");

	private final TurnHistory turnHistory;

	private final SchemaRebuilder schemaRebuilder;

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		FollowUpDecision decision = StateUtil.getObjectValue(state, FOLLOW_UP_DECISION, FollowUpDecision.class,
				(FollowUpDecision) null);
		if (decision == null) {
			decision = new FollowUpDecision();
		}
		String agentId = StateUtil.getStringValue(state, AGENT_ID);
		Integer baseTurn = decision.getBasedOnTurn();

		TurnHistory.Entry parent = null;
		List<String> tables = List.of();
		SchemaRebuilder.Rebuilt rebuilt = null;
		try {
			parent = decision.getParentTurnId() == null ? null : turnHistory.find(decision.getParentTurnId());
			tables = tableNames(parent);
			rebuilt = tables.isEmpty() ? null : schemaRebuilder.rebuild(agentId, tables);
		}
		catch (RuntimeException e) {
			log.warn("Failed to restore the schema of turn {}", decision.getParentTurnId(), e);
		}

		Map<String, Object> result = new HashMap<>();
		String message;
		if (rebuilt == null) {
			decision.setExecuted(FollowUpDecision.EXECUTED_FULL);
			decision.setFallback("无法还原第 " + baseTurn + " 轮的选表");
			result.put(FOLLOW_UP_BASE, "");
			message = "无法沿用第 " + baseTurn + " 轮的选表，改为完整分析。";
		}
		else {
			decision.setReused(reusedArtifacts(parent));
			decision.setSkippedNodes(SKIPPED_NODES);
			// 选表原因沿用依据的那一轮，记录器把它一起复制进本轮的 SCHEMA
			rebuilt.schema().setSelectionReason(textOf(parent.get(ArtifactKind.SCHEMA, 0), "reason"));
			result.put(TABLE_RELATION_OUTPUT, rebuilt.schema());
			result.put(GENEGRATED_SEMANTIC_MODEL_PROMPT, rebuilt.semanticModelPrompt());
			result.put(DB_DIALECT_TYPE, rebuilt.dialect());
			result.put(FOLLOW_UP_BASE, baseText(decision, parent));
			message = "沿用第 " + baseTurn + " 轮的 " + tables.size() + " 张表（" + String.join("、", tables)
					+ "），跳过表召回、选表和可行性评估。";
		}
		result.put(FOLLOW_UP_DECISION, decision);
		log.info("Turn reuse based on turn {}: executed={}, tables={}", baseTurn, decision.getExecuted(), tables);

		Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGeneratorWithMessages(this.getClass(),
				state, v -> result, Flux.just(ChatResponseUtil.createResponse(message)));
		return Map.of(FOLLOW_UP_DECISION, generator);
	}

	private static String textOf(JsonNode node, String field) {
		JsonNode value = node == null ? null : node.get(field);
		return value != null && value.isTextual() && StringUtils.isNotBlank(value.asText()) ? value.asText().trim()
				: null;
	}

	private static List<String> tableNames(TurnHistory.Entry entry) {
		List<String> names = new ArrayList<>();
		JsonNode schema = entry == null ? null : entry.get(ArtifactKind.SCHEMA, 0);
		if (schema != null) {
			schema.path("tables").forEach(table -> {
				if (StringUtils.isNotBlank(table.path("name").asText())) {
					names.add(table.path("name").asText());
				}
			});
		}
		return names;
	}

	private static List<String> reusedArtifacts(TurnHistory.Entry parent) {
		List<String> reused = new ArrayList<>(List.of(ArtifactKind.SCHEMA.name()));
		if (parent.get(ArtifactKind.PLAN, 0) != null) {
			reused.add(ArtifactKind.PLAN.name());
		}
		parent.steps(ArtifactKind.SQL).keySet().forEach(step -> reused.add(ArtifactKind.SQL.name() + "#" + step));
		return reused;
	}

	/**
	 * 给规划和 SQL 生成的说明。例如：
	 *
	 * <pre>
	 * 本轮是在第 1 轮基础上的修改。
	 * 变化：增加条件：地区 = 华东
	 * 第 1 轮的计划：1. 按月统计 2025 年销售额（扣除退款）
	 * 第 1 轮第 1 步的 SQL：SELECT …
	 * 要求：在第 1 轮的计划和 SQL 基础上修改，保留没有提到的条件和口径。
	 * </pre>
	 */
	static String baseText(FollowUpDecision decision, TurnHistory.Entry parent) {
		int turnNo = parent.turn().getTurnNo();
		StringBuilder text = new StringBuilder();
		text.append("本轮是在第 ").append(turnNo).append(" 轮基础上的修改。\n");
		List<String> changes = new ArrayList<>();
		for (Map<String, String> change : decision.getChanges()) {
			String label = CHANGE_LABELS.getOrDefault(change.get("type"), change.get("type"));
			changes.add(StringUtils.isBlank(change.get("value")) ? label : label + "：" + change.get("value"));
		}
		text.append("变化：").append(changes.isEmpty() ? "无（按同样的口径重新计算）" : String.join("；", changes)).append("\n");
		String understanding = textOf(parent.get(ArtifactKind.QUERY, 0), "understanding");
		if (understanding != null) {
			text.append("第 ").append(turnNo).append(" 轮的理解：").append(understanding).append("\n");
		}
		String reason = textOf(parent.get(ArtifactKind.SCHEMA, 0), "reason");
		if (reason != null) {
			text.append("第 ").append(turnNo).append(" 轮的选表原因：").append(reason).append("\n");
		}
		JsonNode plan = parent.get(ArtifactKind.PLAN, 0);
		if (plan != null) {
			List<String> steps = new ArrayList<>();
			plan.path("steps").forEach(step -> {
				if (step.path("instruction").isTextual() && StringUtils.isNotBlank(step.path("instruction").asText())) {
					steps.add(step.path("step").asInt() + ". " + step.path("instruction").asText().trim());
				}
			});
			if (!steps.isEmpty()) {
				text.append("第 ").append(turnNo).append(" 轮的计划：").append(String.join("；", steps)).append("\n");
			}
		}
		parent.steps(ArtifactKind.SQL).forEach((step, sql) -> {
			if (sql.hasNonNull("sql")) {
				text.append("第 ")
					.append(turnNo)
					.append(" 轮第 ")
					.append(step)
					.append(" 步的 SQL：")
					.append(StringUtils.abbreviate(sql.get("sql").asText(), SQL_MAX_CHARS))
					.append("\n");
			}
		});
		text.append("要求：在第 ").append(turnNo).append(" 轮的计划和 SQL 基础上修改，保留没有提到的条件和口径。");
		return text.toString();
	}

}
