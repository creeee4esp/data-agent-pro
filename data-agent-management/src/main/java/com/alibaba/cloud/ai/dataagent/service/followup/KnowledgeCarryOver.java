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

import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.entity.AgentKnowledge;
import com.alibaba.cloud.ai.dataagent.entity.BusinessKnowledge;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceMapper;
import com.alibaba.cloud.ai.dataagent.mapper.AgentKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.mapper.BusinessKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import com.alibaba.cloud.ai.dataagent.service.knowledge.AgentKnowledgeRetriever;
import com.alibaba.cloud.ai.dataagent.util.DocumentConverterUtil;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 追问时沿用依据那一轮用到的知识（docs/specs/2026-12-30-follow-up-reuse-v2-spec.md）：按那一轮 EVIDENCE 产物里的 id
 * 取当前内容，这一轮已经召回到的跳过；已删除、关闭召回、不是当前数据源的业务知识跳过。不调模型。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KnowledgeCarryOver {

	private final TurnHistory turnHistory;

	private final BusinessKnowledgeMapper businessKnowledgeMapper;

	private final AgentKnowledgeMapper agentKnowledgeMapper;

	private final AgentKnowledgeRetriever agentKnowledgeRetriever;

	private final AgentDatasourceMapper agentDatasourceMapper;

	/** 沿用的知识：拼进 EVIDENCE 的文字，以及要并进 EVIDENCE_ITEMS 的条目 */
	public record Carried(String text, List<Map<String, Object>> items) {

		public boolean isEmpty() {
			return items.isEmpty();
		}

	}

	/**
	 * @param parentTurnId 依据的那一轮
	 * @param currentItems 这一轮已经召回到的知识，重复的不再沿用
	 */
	public Carried carry(String agentId, String parentTurnId, Integer basedOnTurn,
			List<Map<String, Object>> currentItems) {
		List<String> lines = new ArrayList<>();
		List<Map<String, Object>> items = new ArrayList<>();
		try {
			TurnHistory.Entry parent = parentTurnId == null ? null : turnHistory.find(parentTurnId);
			JsonNode evidence = parent == null ? null : parent.get(ArtifactKind.EVIDENCE, 0);
			if (evidence == null || StringUtils.isBlank(agentId)) {
				return new Carried("", items);
			}
			Set<String> seen = new HashSet<>();
			if (currentItems != null) {
				currentItems.forEach(item -> seen.add(key(item.get("kind"), item.get("id"), item.get("chunkId"))));
			}
			Integer datasourceId = agentDatasourceMapper.selectActiveDatasourceIdByAgentId(Long.valueOf(agentId));
			List<String> parentIds = new ArrayList<>();
			Map<String, JsonNode> chunkItems = new LinkedHashMap<>();
			for (JsonNode item : evidence.path("items")) {
				String kind = item.path("kind").asText();
				String chunkId = item.hasNonNull("chunkId") ? item.get("chunkId").asText() : null;
				if (!seen.add(key(kind, item.path("id").asText(), chunkId))) {
					continue;
				}
				if (DocumentMetadataConstant.BUSINESS_TERM.equals(kind)) {
					BusinessKnowledge knowledge = businessKnowledgeMapper.selectById(item.path("id").asLong());
					if (knowledge != null && Integer.valueOf(1).equals(knowledge.getIsRecall()) && datasourceId != null
							&& knowledge.getDatasourceId() != null
							&& knowledge.getDatasourceId().longValue() == datasourceId.longValue()) {
						lines.add(DocumentConverterUtil.convertBusinessKnowledgeToDocument(knowledge).getText());
						items.add(copy(item));
					}
				}
				else if (chunkId == null) {
					AgentKnowledge knowledge = agentKnowledgeMapper.selectById(item.path("id").asInt());
					if (recalled(knowledge)) {
						lines.add("[来源: " + StringUtils.defaultIfBlank(knowledge.getTitle(), "知识库") + "] Q: "
								+ knowledge.getQuestion() + " A: " + knowledge.getContent());
						items.add(copy(item));
					}
				}
				else {
					parentIds.add(chunkId);
					chunkItems.put(chunkId, item);
				}
			}
			if (!parentIds.isEmpty()) {
				Map<String, String> texts = agentKnowledgeRetriever.loadParentTexts(agentId, parentIds);
				for (Map.Entry<String, JsonNode> e : chunkItems.entrySet()) {
					String text = texts.get(e.getKey());
					AgentKnowledge knowledge = agentKnowledgeMapper.selectById(e.getValue().path("id").asInt());
					// 没有父子分块的旧数据按 id 取不到正文，跳过
					if (text != null && recalled(knowledge)) {
						lines.add("[来源: " + StringUtils.defaultIfBlank(knowledge.getTitle(), "文档") + "] " + text);
						items.add(copy(e.getValue()));
					}
				}
			}
		}
		catch (RuntimeException e) {
			log.warn("Failed to carry over the knowledge of turn {}", parentTurnId, e);
			return new Carried("", List.of());
		}
		if (items.isEmpty()) {
			return new Carried("", items);
		}
		String text = "沿用第 " + basedOnTurn + " 轮用到的知识：\n" + String.join("\n", lines);
		return new Carried(text, items);
	}

	private static boolean recalled(AgentKnowledge knowledge) {
		return knowledge != null && Integer.valueOf(1).equals(knowledge.getIsRecall());
	}

	private static String key(Object kind, Object id, Object chunkId) {
		return kind + "#" + id + "#" + (chunkId == null ? "" : chunkId);
	}

	private static Map<String, Object> copy(JsonNode item) {
		Map<String, Object> map = new LinkedHashMap<>();
		item.fields()
			.forEachRemaining(e -> map.put(e.getKey(), e.getValue().isNumber() ? e.getValue().numberValue()
					: e.getValue().isNull() ? null : e.getValue().asText()));
		return map;
	}

}
