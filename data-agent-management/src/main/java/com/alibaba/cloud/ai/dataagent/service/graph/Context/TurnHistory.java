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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 从问答轮次和产物读出已完成的轮次，并把每一轮写成一张卡片给模型看（spec 5.4）。多轮历史和摘要共用这里，两处的轮次和格式因此一致。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TurnHistory {

	static final int UNDERSTANDING_MAX_CHARS = 100;

	static final int REASON_MAX_CHARS = 100;

	static final int THOUGHT_MAX_CHARS = 150;

	static final int SQL_MAX_CHARS = 1500;

	static final int RESULT_ROWS_MAX_CHARS = 500;

	static final int ANSWER_MAX_CHARS = 300;

	static final int KNOWLEDGE_MAX_NAMES = 10;

	/** 卡片的详细程度 */
	public enum Detail {

		/** 多轮历史里的轮次：带 SQL 和结果形状 */
		CONTEXT,

		/** 多轮历史里的最近一轮：再带前几行结果数据，用于"最高的那个月"这类指代 */
		LATEST,

		/** 交给摘要的轮次：不带 SQL 和结果数据 */
		SUMMARY

	}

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
	 * 一轮的卡片。每行只在有内容时出现，例如：
	 *
	 * <pre>
	 * 第 3 轮问：只看6月以后的呢（在第 2 轮基础上修改）
	 *   理解：沿用第 2 轮的华东和月度口径，"6月以后"指 2025-07 至 2025-12
	 *   口径：统计 2025 年 7 月至 12 月华东地区各月的销售额
	 *   选表：同第 2 轮
	 *   思路：按省份关联大区筛选华东，按月汇总
	 *   第 1 步 SQL：SELECT …
	 *   第 1 步结果：6 行（stat_month, sales_amount）：2025-07 1207493.20；……
	 * </pre>
	 */
	public String format(Entry entry, Detail detail) {
		ChatTurn turn = entry.turn();
		StringBuilder text = new StringBuilder();
		text.append("第 ").append(turn.getTurnNo()).append(" 轮问：").append(turn.getQuestion());
		Integer parentNo = parentTurnNo(turn);
		List<String> notes = new ArrayList<>();
		if (parentNo != null) {
			notes.add(relation(turn.getFollowUpType(), parentNo));
		}
		List<String> steering = steeringTexts(entry.get(ArtifactKind.STEERING, 0));
		if (!steering.isEmpty()) {
			notes.add("运行中补充：" + String.join("；", steering));
		}
		if (!notes.isEmpty()) {
			text.append("（").append(String.join("；", notes)).append("）");
		}

		line(text, "知识", knowledge(entry.get(ArtifactKind.EVIDENCE, 0)));
		JsonNode query = entry.get(ArtifactKind.QUERY, 0);
		line(text, "理解", abbreviate(textOf(query, "understanding"), UNDERSTANDING_MAX_CHARS));
		line(text, "口径", textOf(query, "resolvedQuery"));

		JsonNode schema = entry.get(ArtifactKind.SCHEMA, 0);
		if (parentNo != null && reusedParentSchema(entry)) {
			// 复用的轮次，选表和原因都和依据的那一轮一样
			line(text, "选表", "同第 " + parentNo + " 轮");
		}
		else {
			line(text, "选表", tables(schema));
			line(text, "原因", abbreviate(textOf(schema, "reason"), REASON_MAX_CHARS));
		}

		line(text, "思路", thought(entry.get(ArtifactKind.PLAN, 0)));

		Map<Integer, JsonNode> results = entry.steps(ArtifactKind.RESULT);
		entry.steps(ArtifactKind.SQL).forEach((step, sql) -> {
			if (detail != Detail.SUMMARY) {
				line(text, "第 " + step + " 步 SQL", abbreviate(oneLine(textOf(sql, "sql")), SQL_MAX_CHARS));
			}
			JsonNode result = results.get(step);
			if (result != null) {
				line(text, "第 " + step + " 步结果", result(result, detail == Detail.LATEST));
			}
		});

		line(text, "回复", abbreviate(textOf(entry.get(ArtifactKind.ANSWER, 0), "text"), ANSWER_MAX_CHARS));
		return text.toString();
	}

	private Integer parentTurnNo(ChatTurn turn) {
		if (StringUtils.isBlank(turn.getParentTurnId())) {
			return null;
		}
		try {
			ChatTurn parent = turnMapper.selectById(turn.getParentTurnId());
			return parent == null ? null : parent.getTurnNo();
		}
		catch (RuntimeException e) {
			log.warn("Failed to look up parent turn {}", turn.getParentTurnId(), e);
			return null;
		}
	}

	private static String relation(String followUpType, int parentNo) {
		if ("EXTEND".equals(followUpType)) {
			return "在第 " + parentNo + " 轮基础上补充数据";
		}
		if ("ABOUT_RESULT".equals(followUpType)) {
			return "追问第 " + parentNo + " 轮的结果";
		}
		return "在第 " + parentNo + " 轮基础上修改";
	}

	/** 这一轮沿用了依据那一轮的选表（复用成功，没有兜底） */
	private static boolean reusedParentSchema(Entry entry) {
		JsonNode route = entry.get(ArtifactKind.ROUTE, 0);
		return route != null && "REUSE".equals(route.path("executed").asText());
	}

	private static void line(StringBuilder text, String label, String value) {
		if (StringUtils.isNotBlank(value)) {
			text.append("\n  ").append(label).append("：").append(value);
		}
	}

	private static String textOf(JsonNode node, String field) {
		JsonNode value = node == null ? null : node.get(field);
		return value != null && value.isTextual() ? value.asText().trim() : null;
	}

	private static String abbreviate(String value, int maxChars) {
		return value == null ? null : StringUtils.abbreviate(value, maxChars);
	}

	private static String oneLine(String sql) {
		return sql == null ? null : sql.replaceAll("\\s+", " ").trim();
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

	/** 这一轮用到的知识名称：去重，最多 KNOWLEDGE_MAX_NAMES 个，超出时写"等 N 条"（spec 4.1） */
	static String knowledge(JsonNode evidence) {
		if (evidence == null) {
			return null;
		}
		LinkedHashSet<String> names = new LinkedHashSet<>();
		evidence.path("items").forEach(item -> {
			String name = item.path("name").asText("").trim();
			if (!name.isEmpty()) {
				names.add(name);
			}
		});
		if (names.isEmpty()) {
			return null;
		}
		List<String> shown = new ArrayList<>(names).subList(0, Math.min(KNOWLEDGE_MAX_NAMES, names.size()));
		String text = String.join("；", shown);
		return names.size() > shown.size() ? text + " 等 " + names.size() + " 条" : text;
	}

	/** 规划的整体思路；从旧聊天记忆迁移来的轮次只有一段 legacyText */
	private String thought(JsonNode plan) {
		String legacy = textOf(plan, "legacyText");
		if (legacy != null) {
			return abbreviate(legacy, properties.getMaxplanlength());
		}
		return abbreviate(textOf(plan, "thoughtProcess"), THOUGHT_MAX_CHARS);
	}

	/** 表名(选中的列)，多张表用"；"分隔 */
	private static String tables(JsonNode schema) {
		List<String> tables = new ArrayList<>();
		if (schema != null) {
			schema.path("tables").forEach(table -> {
				List<String> columns = new ArrayList<>();
				table.path("columns").forEach(column -> columns.add(column.asText()));
				tables.add(table.path("name").asText() + "(" + String.join(", ", columns) + ")");
			});
		}
		return String.join("；", tables);
	}

	/** "12 行（stat_month, sales_amount）"；withRows 时再带前几行数据，合计不超过 RESULT_ROWS_MAX_CHARS */
	private static String result(JsonNode result, boolean withRows) {
		List<String> columns = new ArrayList<>();
		result.path("columns").forEach(column -> columns.add(column.asText()));
		int rowCount = result.path("rowCount").asInt();
		StringBuilder text = new StringBuilder();
		text.append(rowCount).append(" 行（").append(String.join(", ", columns)).append("）");
		JsonNode rows = result.path("rows");
		if (!withRows || !rows.isArray() || rows.isEmpty()) {
			return text.toString();
		}
		List<String> lines = new ArrayList<>();
		int length = 0;
		boolean cut = false;
		for (JsonNode row : rows) {
			List<String> values = new ArrayList<>();
			row.forEach(value -> values.add(value.isNull() ? "NULL" : value.asText()));
			String line = String.join(" ", values);
			if (length + line.length() > RESULT_ROWS_MAX_CHARS) {
				cut = true;
				break;
			}
			lines.add(line);
			length += line.length() + 1;
		}
		if (lines.isEmpty()) {
			return text.toString();
		}
		text.append("：").append(String.join("；", lines));
		if (cut || lines.size() < rowCount) {
			text.append("；……");
		}
		return text.toString();
	}

}
