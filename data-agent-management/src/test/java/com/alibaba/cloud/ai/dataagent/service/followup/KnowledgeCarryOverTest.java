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

import com.alibaba.cloud.ai.dataagent.entity.AgentKnowledge;
import com.alibaba.cloud.ai.dataagent.entity.BusinessKnowledge;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceMapper;
import com.alibaba.cloud.ai.dataagent.mapper.AgentKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.mapper.BusinessKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import com.alibaba.cloud.ai.dataagent.service.knowledge.AgentKnowledgeRetriever;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeCarryOverTest {

	private static AgentKnowledge agentKnowledge(int id, String title, String question, String content) {
		AgentKnowledge knowledge = new AgentKnowledge();
		knowledge.setId(id);
		knowledge.setTitle(title);
		knowledge.setQuestion(question);
		knowledge.setContent(content);
		knowledge.setIsRecall(1);
		return knowledge;
	}

	@Test
	void carriesWhatThisTurnDidNotRecall_skipsUnusableKnowledge() throws Exception {
		TurnHistory history = mock(TurnHistory.class);
		BusinessKnowledgeMapper business = mock(BusinessKnowledgeMapper.class);
		AgentKnowledgeMapper agent = mock(AgentKnowledgeMapper.class);
		AgentKnowledgeRetriever retriever = mock(AgentKnowledgeRetriever.class);
		AgentDatasourceMapper datasources = mock(AgentDatasourceMapper.class);
		when(datasources.selectActiveDatasourceIdByAgentId(1L)).thenReturn(3);
		when(history.find("t1")).thenReturn(new TurnHistory.Entry(ChatTurn.builder().turnNo(1).build(),
				Map.of("EVIDENCE#0", JsonUtil.getObjectMapper().readTree("""
						{"items":[
						  {"kind":"businessTerm","id":12,"name":"GMV"},
						  {"kind":"businessTerm","id":13,"name":"大区"},
						  {"kind":"businessTerm","id":14,"name":"旧库指标"},
						  {"kind":"agentKnowledge","type":"FAQ","id":3,"name":"退款怎么算"},
						  {"kind":"agentKnowledge","type":"DOCUMENT","id":5,"name":"订单分析规范","chunkId":"p-1"}]}
						"""))));
		when(business.selectById(12L)).thenReturn(BusinessKnowledge.builder()
			.id(12L)
			.agentId(1L)
			.businessTerm("GMV")
			.description("已支付订单金额")
			.isRecall(1)
			.datasourceId(3L)
			.build());
		when(business.selectById(14L)).thenReturn(BusinessKnowledge.builder()
			.id(14L)
			.agentId(1L)
			.businessTerm("旧库指标")
			.isRecall(1)
			.datasourceId(1L)
			.build());
		when(agent.selectById(3)).thenReturn(agentKnowledge(3, "退款FAQ", "退款怎么算", "只统计已入库退货"));
		when(agent.selectById(5)).thenReturn(agentKnowledge(5, "订单分析规范", null, null));
		when(retriever.loadParentTexts(eq("1"), eq(List.of("p-1")))).thenReturn(Map.of("p-1", "要排除测试订单"));

		KnowledgeCarryOver.Carried carried = new KnowledgeCarryOver(history, business, agent, retriever, datasources)
			.carry("1", "t1", 1, List.of(Map.of("kind", "businessTerm", "id", 13L, "name", "大区")));

		assertEquals(List.of("GMV", "退款怎么算", "订单分析规范"),
				carried.items().stream().map(item -> item.get("name")).toList());
		assertTrue(carried.text().startsWith("沿用第 1 轮用到的知识："));
		assertTrue(carried.text().contains("业务名词: GMV, 说明: 已支付订单金额"));
		assertTrue(carried.text().contains("[来源: 退款FAQ] Q: 退款怎么算 A: 只统计已入库退货"));
		assertTrue(carried.text().contains("[来源: 订单分析规范] 要排除测试订单"));
	}

	@Test
	void nothingToCarryWithoutTheEvidenceRecord() {
		TurnHistory history = mock(TurnHistory.class);
		when(history.find("t1")).thenReturn(new TurnHistory.Entry(ChatTurn.builder().turnNo(1).build(), Map.of()));

		KnowledgeCarryOver.Carried carried = new KnowledgeCarryOver(history, mock(BusinessKnowledgeMapper.class),
				mock(AgentKnowledgeMapper.class), mock(AgentKnowledgeRetriever.class),
				mock(AgentDatasourceMapper.class))
			.carry("1", "t1", 1, List.of());

		assertTrue(carried.isEmpty());
	}

}
