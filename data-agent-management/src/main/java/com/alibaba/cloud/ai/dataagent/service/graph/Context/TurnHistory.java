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
package com.alibaba.cloud.ai.dataagent.service.graph.Context;

import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurnArtifact;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnArtifactMapper;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 从问答轮次和产物读出已完成的轮次，并格式化成给模型看的文本（spec 5.4）。多轮历史和摘要共用这里，两处的轮次和格式因此一致。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TurnHistory {

	private static final int SQL_MAX_CHARS = 1500;

	private static final int ANSWER_MAX_CHARS = 300;

	private final ChatTurnMapper turnMapper;

	private final ChatTurnArtifactMapper artifactMapper;

	private final DataAgentProperties properties;

	/** 一个已完成的轮次和它的产物（key 为 "类型#步骤号"，值是解析后的 payload）。 */
	public record Entry(ChatTurn turn, Map<String, JsonNode> artifacts) {

		public JsonNode get(ArtifactKind kind, int stepNo) {
			return artifacts.get(kind.name() + "#" + stepNo);
		}

		/** 某类步骤级产物，按步骤号排序 */
		public Map<Integer, JsonNode> steps(ArtifactKind kind) {
			Map<Integer, JsonNode> steps = new TreeMap<>();
			artifacts.forEach((key, value) -> {
				String[] parts = key.split("#");
				int step = Integer.parseInt(parts[1]);
				if (parts[0].equals(kind.name()) && step > 0) {
					steps.put(step, value);
				}
			});
			return steps;
		}

	}

	/** 会话里轮次号大于 afterTurnNo 的已完成轮次数。 */
	public int countCompletedAfter(String sessionId, int afterTurnNo) {
		return turnMapper.countCompletedAfter(sessionId, afterTurnNo);
	}

	/** 会话里轮次号大于 afterTurnNo 的已完成轮次和它们的产物，按轮次号排序。 */
	public List<Entry> completedAfter(String sessionId, int afterTurnNo) {
		return withArtifacts(turnMapper.selectCompletedAfter(sessionId, afterTurnNo));
	}

	/** 可以作为追问依据的轮次和它们的产物（见 {@link ChatTurnMapper#selectRecentReusable}），按轮次号排序。 */
	public List<Entry> recentReusable(String sessionId, LocalDateTime finishedAfter, int limit) {
		List<ChatTurn> turns = new ArrayList<>(turnMapper.selectRecentReusable(sessionId, finishedAfter, limit));
		Collections.reverse(turns);
		return withArtifacts(turns);
	}

	/** 指定轮次和它的产物；不存在时返回 null。 */
	public Entry find(String turnId) {
		ChatTurn turn = turnMapper.selectById(turnId);
		return turn == null ? null : withArtifacts(List.of(turn)).get(0);
	}

	private List<Entry> withArtifacts(List<ChatTurn> turns) {
		if (turns.isEmpty()) {
			return List.of();
		}
		Map<String, Map<String, JsonNode>> byTurn = new LinkedHashMap<>();
		turns.forEach(turn -> byTurn.put(turn.getId(), new LinkedHashMap<>()));
		for (ChatTurnArtifact artifact : artifactMapper.selectByTurnIds(new ArrayList<>(byTurn.keySet()))) {
			Map<String, JsonNode> artifacts = byTurn.get(artifact.getTurnId());
			if (artifacts == null) {
				continue;
			}
			try {
				artifacts.put(artifact.getKind() + "#" + artifact.getStepNo(),
						JsonUtil.getObjectMapper().readTree(artifact.getPayload()));
			}
			catch (Exception e) {
				log.warn("Skip unreadable {} artifact of turn {}", artifact.getKind(), artifact.getTurnId(), e);
			}
		}
		List<Entry> entries = new ArrayList<>(turns.size());
		turns.forEach(turn -> entries.add(new Entry(turn, byTurn.get(turn.getId()))));
		return entries;
	}

	/**
	 * 一轮的文本。例如：
	 *
	 * <pre>
	 * 第 1 轮问：2025 年各月的销售额是多少？（运行中补充：销售额要扣除退款）
	 *   口径：统计 2025 年各月已支付订单的销售额（扣除退款）
	 *   计划：按月统计 2025 年销售额（扣除退款）
	 *   用表：trade_order、pay_refund
	 *   第 1 步 SQL：SELECT …
	 *   第 1 步结果：12 行，列 month、sales
	 * </pre>
	 * @param withSql 是否带上 SQL（只有最近几轮带，控制长度）
	 */
	public String format(Entry entry, boolean withSql) {
		StringBuilder text = new StringBuilder();
		text.append("第 ").append(entry.turn().getTurnNo()).append(" 轮问：").append(entry.turn().getQuestion());
		List<String> steering = steeringTexts(entry.get(ArtifactKind.STEERING, 0));
		if (!steering.isEmpty()) {
			text.append("（运行中补充：").append(String.join("；", steering)).append("）");
		}
		JsonNode frame = entry.get(ArtifactKind.FRAME, 0);
		if (frame != null && frame.hasNonNull("resolvedQuery")) {
			line(text, "口径", frame.get("resolvedQuery").asText());
		}
		String plan = planText(entry.get(ArtifactKind.PLAN, 0));
		if (StringUtils.isNotBlank(plan)) {
			line(text, "计划", StringUtils.abbreviate(plan, properties.getMaxplanlength()));
		}
		List<String> tables = tableNames(entry.get(ArtifactKind.SCHEMA, 0));
		if (!tables.isEmpty()) {
			line(text, "用表", String.join("、", tables));
		}
		Map<Integer, JsonNode> results = entry.steps(ArtifactKind.RESULT);
		entry.steps(ArtifactKind.SQL).forEach((step, sql) -> {
			if (withSql && sql.hasNonNull("sql")) {
				line(text, "第 " + step + " 步 SQL", StringUtils.abbreviate(sql.get("sql").asText(), SQL_MAX_CHARS));
			}
			JsonNode result = results.get(step);
			if (result != null) {
				line(text, "第 " + step + " 步结果", resultShape(result));
			}
		});
		JsonNode answer = entry.get(ArtifactKind.ANSWER, 0);
		if (answer != null && answer.hasNonNull("text")) {
			line(text, "回复", StringUtils.abbreviate(answer.get("text").asText(), ANSWER_MAX_CHARS));
		}
		return text.toString();
	}

	private static void line(StringBuilder text, String label, String value) {
		text.append("\n  ").append(label).append("：").append(value);
	}

	private static List<String> steeringTexts(JsonNode steering) {
		List<String> texts = new ArrayList<>();
		if (steering != null) {
			steering.path("items").forEach(item -> {
				if (StringUtils.isNotBlank(item.path("text").asText())) {
					texts.add(item.path("text").asText().trim());
				}
			});
		}
		return texts;
	}

	/** 各步骤的 instruction 用"；"连起来；从旧聊天记忆迁移来的轮次只有一段 legacyText */
	private static String planText(JsonNode plan) {
		if (plan == null) {
			return null;
		}
		if (plan.hasNonNull("legacyText")) {
			return plan.get("legacyText").asText();
		}
		List<String> steps = new ArrayList<>();
		plan.path("steps").forEach(step -> {
			// 报告步骤没有 instruction（JSON null），asText() 会得到 "null"
			if (step.path("instruction").isTextual() && StringUtils.isNotBlank(step.path("instruction").asText())) {
				steps.add(step.path("instruction").asText().trim());
			}
		});
		return String.join("；", steps);
	}

	private static List<String> tableNames(JsonNode schema) {
		List<String> names = new ArrayList<>();
		if (schema != null) {
			schema.path("tables").forEach(table -> names.add(table.path("name").asText()));
		}
		return names;
	}

	private static String resultShape(JsonNode result) {
		List<String> columns = new ArrayList<>();
		result.path("columns").forEach(column -> columns.add(column.asText()));
		return result.path("rowCount").asInt() + " 行，列 " + String.join("、", columns);
	}

}
