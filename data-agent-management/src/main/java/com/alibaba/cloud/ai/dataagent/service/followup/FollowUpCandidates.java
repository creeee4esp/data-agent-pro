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

import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 追问候选（spec 6.2）：最近几个已完成、有选表和 SQL、而且不太旧的轮次。不调模型，在新问题开始时组装，写进状态
 * FOLLOW_UP_CANDIDATES，由问题改写节点格式化进 prompt。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FollowUpCandidates {

	static final String NONE = "(无)";

	private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
	};

	private final TurnHistory turnHistory;

	private final DataAgentProperties properties;

	/**
	 * @param forceNew 用户要求"完整重新分析"
	 * @return 候选，按轮次号排序；关闭、forceNew 或出错时为空
	 */
	public List<Map<String, Object>> build(String sessionId, boolean forceNew) {
		DataAgentProperties.FollowUp config = properties.getFollowUp();
		if (forceNew || !config.isEnabled() || StringUtils.isBlank(sessionId)) {
			return new ArrayList<>();
		}
		try {
			List<Map<String, Object>> candidates = new ArrayList<>();
			for (TurnHistory.Entry entry : turnHistory.recentReusable(sessionId,
					LocalDateTime.now().minus(config.getMaxAge()), config.getCandidateTurns())) {
				candidates.add(toCandidate(entry));
			}
			return candidates;
		}
		catch (RuntimeException e) {
			// 候选只影响是否复用，取不到就按新问题处理
			log.warn("Failed to build follow-up candidates for session {}", sessionId, e);
			return new ArrayList<>();
		}
	}

	private static Map<String, Object> toCandidate(TurnHistory.Entry entry) {
		Map<String, Object> candidate = new LinkedHashMap<>();
		candidate.put("turnNo", entry.turn().getTurnNo());
		candidate.put("turnId", entry.turn().getId());
		candidate.put("question", entry.turn().getQuestion());
		JsonNode frame = entry.get(ArtifactKind.FRAME, 0);
		candidate.put("resolvedQuery", frame == null ? null : frame.path("resolvedQuery").asText(null));
		candidate.put("frame", frame == null ? null : JsonUtil.getObjectMapper().convertValue(frame, MAP));
		List<Map<String, Object>> tables = new ArrayList<>();
		entry.get(ArtifactKind.SCHEMA, 0).path("tables").forEach(table -> {
			List<String> columns = new ArrayList<>();
			table.path("columns").forEach(column -> columns.add(column.asText()));
			Map<String, Object> row = new LinkedHashMap<>();
			row.put("name", table.path("name").asText());
			row.put("columns", columns);
			tables.add(row);
		});
		candidate.put("tables", tables);
		return candidate;
	}

	/**
	 * 给问题改写 prompt 的文本。例如：
	 *
	 * <pre>
	 * 第 1 轮问：2025 年各月的销售额是多少？
	 *   口径：统计 2025 年各月已支付订单的销售额（扣除退款）
	 *   框架：指标 销售额（扣除退款）；维度 月份；时间 2025-01-01 至 2025-12-31
	 *   用表（只列出那一轮用到的列）：trade_order(order_id, pay_amount, pay_time)；pay_refund(order_id, refund_amount)
	 * </pre>
	 */
	public static String format(List<Map<String, Object>> candidates) {
		if (candidates == null || candidates.isEmpty()) {
			return NONE;
		}
		List<String> parts = new ArrayList<>();
		for (Map<String, Object> candidate : candidates) {
			StringBuilder text = new StringBuilder();
			text.append("第 ").append(candidate.get("turnNo")).append(" 轮问：").append(candidate.get("question"));
			if (candidate.get("resolvedQuery") != null) {
				text.append("\n  口径：").append(candidate.get("resolvedQuery"));
			}
			String frame = frameText(candidate.get("frame"));
			if (!frame.isEmpty()) {
				text.append("\n  框架：").append(frame);
			}
			List<String> tables = new ArrayList<>();
			if (candidate.get("tables") instanceof List<?> list) {
				for (Object item : list) {
					if (item instanceof Map<?, ?> table) {
						Object columns = table.get("columns");
						tables.add(table.get("name") + "("
								+ (columns instanceof List<?> cols ? StringUtils.join(cols, ", ") : "") + ")");
					}
				}
			}
			text.append("\n  用表（只列出那一轮用到的列）：").append(String.join("；", tables));
			parts.add(text.toString());
		}
		return String.join("\n", parts);
	}

	private static String frameText(Object frame) {
		if (!(frame instanceof Map<?, ?> map)) {
			return "";
		}
		List<String> parts = new ArrayList<>();
		addList(parts, "指标", map.get("metrics"));
		addList(parts, "维度", map.get("dimensions"));
		addList(parts, "条件", map.get("filters"));
		if (map.get("timeRange") instanceof Map<?, ?> range && (range.get("from") != null || range.get("to") != null)) {
			parts
				.add("时间 " + Objects.toString(range.get("from"), "?") + " 至 " + Objects.toString(range.get("to"), "?"));
		}
		if (map.get("compareTo") != null && StringUtils.isNotBlank(map.get("compareTo").toString())) {
			parts.add("对比 " + map.get("compareTo"));
		}
		return String.join("；", parts);
	}

	private static void addList(List<String> parts, String label, Object values) {
		if (values instanceof List<?> list && !list.isEmpty()) {
			parts.add(label + " " + StringUtils.join(list, "、"));
		}
	}

}
