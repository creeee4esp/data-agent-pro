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

import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.service.followup.SchemaRebuilder;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.NodeExecution;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;
import static com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.execute;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link TurnReuseNode}：还原状态，以及还原失败时降级（spec 6.5、6.9）。
 */
class TurnReuseNodeTest {

	private TurnHistory turnHistory;

	private SchemaRebuilder schemaRebuilder;

	private TurnReuseNode node;

	@BeforeEach
	void setUp() {
		turnHistory = mock(TurnHistory.class);
		schemaRebuilder = mock(SchemaRebuilder.class);
		node = new TurnReuseNode(turnHistory, schemaRebuilder);
	}

	private static JsonNode json(String text) throws Exception {
		return JsonUtil.getObjectMapper().readTree(text);
	}

	private static TurnHistory.Entry parentTurn(boolean withSchema) throws Exception {
		Map<String, JsonNode> artifacts = new LinkedHashMap<>();
		if (withSchema) {
			artifacts.put("SCHEMA#0",
					json("{\"dialect\":\"mysql\",\"tables\":[{\"name\":\"trade_order\",\"columns\":[\"pay_amount\"]},"
							+ "{\"name\":\"pay_refund\",\"columns\":[\"refund_amount\"]}]}"));
		}
		artifacts.put("PLAN#0",
				json("{\"steps\":[{\"step\":1,\"tool\":\"SQL_GENERATE_NODE\",\"instruction\":\"按月统计 2025 年销售额\"},"
						+ "{\"step\":2,\"tool\":\"REPORT_GENERATOR_NODE\",\"instruction\":null}]}"));
		artifacts.put("SQL#1", json(
				"{\"instruction\":\"按月统计\",\"sql\":\"SELECT month, SUM(pay_amount) FROM trade_order GROUP BY month\"}"));
		return new TurnHistory.Entry(ChatTurn.builder().id("turn-a").turnNo(1).question("各月销售额").build(), artifacts);
	}

	private static FollowUpDecision refine() {
		FollowUpDecision decision = new FollowUpDecision();
		decision.setRule("R-REFINE");
		decision.setType("REFINE");
		decision.setBasedOnTurn(1);
		decision.setParentTurnId("turn-a");
		decision.setExecuted(FollowUpDecision.EXECUTED_REUSE);
		decision.setChanges(List.of(Map.of("type", "ADD_FILTER", "value", "地区 = 华东")));
		return decision;
	}

	private static OverAllState state(Object decision) {
		OverAllState state = new OverAllState();
		state.registerKeyAndStrategy(FOLLOW_UP_DECISION, new ReplaceStrategy());
		state.registerKeyAndStrategy(AGENT_ID, new ReplaceStrategy());
		state.updateState(Map.of(FOLLOW_UP_DECISION, decision, AGENT_ID, "1"));
		return state;
	}

	@Test
	void restoresSchemaSemanticModelDialectAndBase() throws Exception {
		SchemaDTO schema = new SchemaDTO();
		when(turnHistory.find("turn-a")).thenReturn(parentTurn(true));
		when(schemaRebuilder.rebuild("1", List.of("trade_order", "pay_refund")))
			.thenReturn(new SchemaRebuilder.Rebuilt(schema, "销售额 = pay_amount", "mysql"));

		NodeExecution execution = execute(node.apply(state(refine())), FOLLOW_UP_DECISION);
		Map<String, Object> result = execution.finalResult();

		assertSame(schema, result.get(TABLE_RELATION_OUTPUT));
		assertEquals("销售额 = pay_amount", result.get(GENEGRATED_SEMANTIC_MODEL_PROMPT));
		assertEquals("mysql", result.get(DB_DIALECT_TYPE));
		FollowUpDecision decision = (FollowUpDecision) result.get(FOLLOW_UP_DECISION);
		assertTrue(decision.isReuse());
		assertEquals(List.of("SCHEMA", "PLAN", "SQL#1"), decision.getReused());
		assertEquals(List.of(SCHEMA_RECALL_NODE, TABLE_RELATION_NODE, FEASIBILITY_ASSESSMENT_NODE),
				decision.getSkippedNodes());
		assertEquals("""
				本轮是在第 1 轮基础上的修改。
				变化：增加条件：地区 = 华东
				第 1 轮的计划：1. 按月统计 2025 年销售额
				第 1 轮第 1 步的 SQL：SELECT month, SUM(pay_amount) FROM trade_order GROUP BY month
				要求：在第 1 轮的计划和 SQL 基础上修改，保留没有提到的条件和口径。""", result.get(FOLLOW_UP_BASE));
		assertTrue(execution.streamedText().contains("沿用第 1 轮的 2 张表（trade_order、pay_refund）"));
	}

	@Test
	void decisionRestoredFromCheckpointAsMap_isReadToo() throws Exception {
		when(turnHistory.find("turn-a")).thenReturn(parentTurn(true));
		when(schemaRebuilder.rebuild(any(), any()))
			.thenReturn(new SchemaRebuilder.Rebuilt(new SchemaDTO(), "", "mysql"));
		Map<?, ?> asMap = JsonUtil.getObjectMapper().convertValue(refine(), Map.class);

		Map<String, Object> result = execute(node.apply(state(asMap)), FOLLOW_UP_DECISION).finalResult();

		assertTrue(((FollowUpDecision) result.get(FOLLOW_UP_DECISION)).isReuse());
		verify(turnHistory).find("turn-a");
	}

	@Test
	void tablesNoLongerExist_fallsBackToTheFullFlow() throws Exception {
		when(turnHistory.find("turn-a")).thenReturn(parentTurn(true));
		when(schemaRebuilder.rebuild(any(), any())).thenReturn(null);

		Map<String, Object> result = execute(node.apply(state(refine())), FOLLOW_UP_DECISION).finalResult();

		FollowUpDecision decision = (FollowUpDecision) result.get(FOLLOW_UP_DECISION);
		assertFalse(decision.isReuse());
		assertEquals("无法还原第 1 轮的选表", decision.getFallback());
		assertEquals("", result.get(FOLLOW_UP_BASE));
		assertFalse(result.containsKey(TABLE_RELATION_OUTPUT));
	}

	@Test
	void parentWithoutSchema_fallsBackWithoutRebuilding() throws Exception {
		when(turnHistory.find("turn-a")).thenReturn(parentTurn(false));

		Map<String, Object> result = execute(node.apply(state(refine())), FOLLOW_UP_DECISION).finalResult();

		assertFalse(((FollowUpDecision) result.get(FOLLOW_UP_DECISION)).isReuse());
		verifyNoInteractions(schemaRebuilder);
	}

	@Test
	void rebuildError_fallsBackInsteadOfFailing() throws Exception {
		when(turnHistory.find("turn-a")).thenReturn(parentTurn(true));
		when(schemaRebuilder.rebuild(any(), any())).thenThrow(new IllegalStateException("vector store down"));

		Map<String, Object> result = execute(node.apply(state(refine())), FOLLOW_UP_DECISION).finalResult();

		assertFalse(((FollowUpDecision) result.get(FOLLOW_UP_DECISION)).isReuse());
	}

	@Test
	void noChanges_saysSoInTheBase() throws Exception {
		FollowUpDecision decision = refine();
		decision.setChanges(List.of());

		String base = TurnReuseNode.baseText(decision, parentTurn(true));

		assertTrue(base.contains("变化：无（按同样的口径重新计算）"));
	}

}
