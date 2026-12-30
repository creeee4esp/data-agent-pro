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
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;

/** 多轮卡片里的"知识"行（stop-explain spec 4.1） */
class TurnHistoryKnowledgeTest {

	private static JsonNode json(String text) throws Exception {
		return JsonUtil.getObjectMapper().readTree(text);
	}

	@Test
	void namesAreDeduplicatedAndLimited() throws Exception {
		assertEquals("GMV；华东大区", TurnHistory.knowledge(
				json("{\"items\":[{\"name\":\"GMV\"},{\"name\":\"华东大区\"},{\"name\":\"GMV\"},{\"name\":\"\"}]}")));

		StringBuilder items = new StringBuilder("{\"items\":[");
		for (int i = 1; i <= 12; i++) {
			items.append(i > 1 ? "," : "").append("{\"name\":\"k").append(i).append("\"}");
		}
		String line = TurnHistory.knowledge(json(items.append("]}").toString()));
		assertEquals("k1；k2；k3；k4；k5；k6；k7；k8；k9；k10 等 12 条", line);

		assertNull(TurnHistory.knowledge(null));
		assertNull(TurnHistory.knowledge(json("{\"items\":[]}")));
	}

	@Test
	void cardShowsTheKnowledgeLine() throws Exception {
		TurnHistory history = new TurnHistory(null, null, new DataAgentProperties());
		ChatTurn turn = mock(ChatTurn.class);
		org.mockito.Mockito.when(turn.getTurnNo()).thenReturn(2);
		org.mockito.Mockito.when(turn.getQuestion()).thenReturn("上个月华东的 GMV 是多少");
		Map<String, JsonNode> artifacts = new LinkedHashMap<>();
		artifacts.put(ArtifactKind.EVIDENCE.name() + "#0", json("{\"items\":[{\"name\":\"GMV\"}]}"));
		artifacts.put(ArtifactKind.ANSWER.name() + "#0", json("{\"text\":\"GMV 为 567.89 万元。\"}"));

		String card = history.format(new TurnHistory.Entry(turn, artifacts), TurnHistory.Detail.CONTEXT);

		assertEquals("第 2 轮问：上个月华东的 GMV 是多少\n  知识：GMV\n  回复：GMV 为 567.89 万元。", card);
	}

}
