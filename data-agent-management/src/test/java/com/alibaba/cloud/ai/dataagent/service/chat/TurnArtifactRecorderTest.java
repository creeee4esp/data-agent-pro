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
package com.alibaba.cloud.ai.dataagent.service.chat;

import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpRouter;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link TurnArtifactRecorder}：用手工构造的节点状态驱动 before / after / onError，检查写出的产物。
 */
class TurnArtifactRecorderTest {

	private static final ObjectMapper MAPPER = JsonUtil.getObjectMapper()
		.copy()
		.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

	private static final String SCHEMA_JSON = """
			{"name":"shop","table":[
			  {"name":"trade_order","column":[{"name":"order_id"},{"name":"pay_amount"}]},
			  {"name":"pay_refund","column":[{"name":"refund_amount"}]}]}
			""";

	private static final String PLAN_JSON = """
			{"thought_process":"按月汇总","execution_plan":[
			  {"step":1,"tool_to_use":"SQL_GENERATE_NODE","tool_parameters":{"instruction":"按月统计销售额"}},
			  {"step":2,"tool_to_use":"SQL_GENERATE_NODE","tool_parameters":{"instruction":"按地区拆分"}}]}
			""";

	private static final RunnableConfig CONFIG = RunnableConfig.builder().threadId("g1").build();

	private TurnArtifactService artifactService;

	private DataAgentProperties properties;

	private TurnService turnService;

	private TurnArtifactRecorder recorder;

	@BeforeEach
	void setUp() {
		artifactService = mock(TurnArtifactService.class);
		properties = new DataAgentProperties();
		turnService = mock(TurnService.class);
		recorder = new TurnArtifactRecorder(artifactService, turnService, properties);
	}

	private static Map<String, Object> state(Object... keyValues) {
		Map<String, Object> state = new HashMap<>();
		state.put(TURN_ID, "turn-1");
		for (int i = 0; i < keyValues.length; i += 2) {
			state.put((String) keyValues[i], keyValues[i + 1]);
		}
		return state;
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> saved(ArtifactKind kind, int step) {
		ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
		verify(artifactService).save(eq("turn-1"), eq(kind), eq(step), payload.capture());
		return (Map<String, Object>) payload.getValue();
	}

	private static String resultJson(int rows) {
		StringBuilder data = new StringBuilder();
		for (int i = 1; i <= rows; i++) {
			data.append(i > 1 ? "," : "")
				.append("{\"sales\":\"")
				.append(i * 10)
				.append("\",\"month\":\"2025-0")
				.append(i)
				.append("\"}");
		}
		return "{\"column\":[\"month\",\"sales\"],\"data\":[" + data + "]}";
	}

	@Test
	void withoutTurnId_recordsNothing() {
		Map<String, Object> state = new HashMap<>();
		state.put(PLANNER_NODE_OUTPUT, PLAN_JSON);

		recorder.before(SQL_EXECUTE_NODE, state, CONFIG, 0L);
		recorder.after(PLANNER_NODE, state, CONFIG, 0L);

		verifyNoInteractions(artifactService);
	}

	@Test
	@SuppressWarnings("unchecked")
	void tableRelation_recordsOnlyTableAndColumnNamesAndDialect() throws Exception {
		SchemaDTO schema = MAPPER.readValue(SCHEMA_JSON, SchemaDTO.class);

		recorder.after(TABLE_RELATION_NODE, state(TABLE_RELATION_OUTPUT, schema, DB_DIALECT_TYPE, "mysql",
				GENEGRATED_SEMANTIC_MODEL_PROMPT, "销售额 = pay_amount"), CONFIG, 0L);

		Map<String, Object> payload = saved(ArtifactKind.SCHEMA, 0);
		// 完整的选表结果和语义模型提示不存：复用时按表名重新生成
		assertEquals(List.of("dialect", "tables", "reason"), List.copyOf(payload.keySet()));
		assertEquals("mysql", payload.get("dialect"));
		List<Map<String, Object>> tables = (List<Map<String, Object>>) payload.get("tables");
		assertEquals("trade_order", tables.get(0).get("name"));
		assertEquals(List.of("order_id", "pay_amount"), tables.get(0).get("columns"));
		assertEquals(List.of("refund_amount"), tables.get(1).get("columns"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void tableRelation_restoredFromCheckpointAsMap_isConvertedToo() throws Exception {
		Map<String, Object> schemaAsMap = MAPPER.readValue(SCHEMA_JSON, Map.class);

		recorder.after(TABLE_RELATION_NODE, state(TABLE_RELATION_OUTPUT, schemaAsMap), CONFIG, 0L);

		List<Map<String, Object>> tables = (List<Map<String, Object>>) saved(ArtifactKind.SCHEMA, 0).get("tables");
		assertEquals(2, tables.size());
	}

	@Test
	void tableRelationWithoutOutput_recordsNothing() {
		recorder.after(TABLE_RELATION_NODE, state(), CONFIG, 0L);

		verifyNoInteractions(artifactService);
	}

	@Test
	@SuppressWarnings("unchecked")
	void planner_clearsOldStepsBeforeSavingTheNewPlan() {
		recorder.after(PLANNER_NODE, state(PLANNER_NODE_OUTPUT, "```json\n" + PLAN_JSON + "\n```"), CONFIG, 0L);

		InOrder order = inOrder(artifactService);
		order.verify(artifactService).clearSteps("turn-1");
		order.verify(artifactService).save(eq("turn-1"), eq(ArtifactKind.PLAN), eq(0), any());
		Map<String, Object> payload = saved(ArtifactKind.PLAN, 0);
		assertEquals("按月汇总", payload.get("thoughtProcess"));
		List<Map<String, Object>> steps = (List<Map<String, Object>>) payload.get("steps");
		assertEquals(2, steps.size());
		assertEquals(2, steps.get(1).get("step"));
		assertEquals("SQL_GENERATE_NODE", steps.get(1).get("tool"));
		assertEquals("按地区拆分", steps.get(1).get("instruction"));
	}

	@Test
	void invalidPlan_isSwallowedAndRecordsNothing() {
		assertDoesNotThrow(() -> recorder.after(PLANNER_NODE, state(PLANNER_NODE_OUTPUT, "not json"), CONFIG, 0L));

		verify(artifactService, never()).save(any(), any(), anyInt(), any());
		verify(artifactService, never()).clearSteps(any());
	}

	@Test
	@SuppressWarnings("unchecked")
	void successfulSqlStep_recordsSqlAndResultUnderTheStepThatRan() {
		recorder.before(SQL_EXECUTE_NODE, state(PLAN_CURRENT_STEP, 2), CONFIG, 0L);
		recorder.after(SQL_EXECUTE_NODE,
				state(PLAN_CURRENT_STEP, 3, PLANNER_NODE_OUTPUT, PLAN_JSON, SQL_GENERATE_OUTPUT,
						"```sql\nSELECT region, SUM(pay_amount) FROM trade_order GROUP BY region\n```",
						SQL_EXECUTE_NODE_OUTPUT, Map.of("step_1", resultJson(1), "step_2", resultJson(2))),
				CONFIG, 0L);

		Map<String, Object> sql = saved(ArtifactKind.SQL, 2);
		assertEquals("SELECT region, SUM(pay_amount) FROM trade_order GROUP BY region", sql.get("sql"));
		assertEquals("按地区拆分", sql.get("instruction"));
		Map<String, Object> result = saved(ArtifactKind.RESULT, 2);
		assertEquals(List.of("month", "sales"), result.get("columns"));
		assertEquals(2, result.get("rowCount"));
		// 按列的顺序取值，不依赖 JSON 里字段的顺序
		assertEquals(List.of("2025-01", "10"), ((List<List<String>>) result.get("rows")).get(0));
		assertEquals(false, result.get("truncated"));
	}

	@Test
	void failedSqlStep_recordsNothing() {
		// 失败时 SqlExecuteNode 不推进步骤号：不能把这次失败的 SQL 记到上一步
		recorder.before(SQL_EXECUTE_NODE, state(PLAN_CURRENT_STEP, 2), CONFIG, 0L);
		recorder.after(SQL_EXECUTE_NODE, state(PLAN_CURRENT_STEP, 2, SQL_GENERATE_OUTPUT, "SELECT broken",
				SQL_EXECUTE_NODE_OUTPUT, Map.of("step_1", resultJson(1))), CONFIG, 0L);

		verifyNoInteractions(artifactService);
	}

	@Test
	void sqlNodeError_dropsTheRememberedStep() {
		recorder.before(SQL_EXECUTE_NODE, state(PLAN_CURRENT_STEP, 1), CONFIG, 0L);
		recorder.onError(SQL_EXECUTE_NODE, state(), new IllegalStateException("boom"), CONFIG);
		recorder.after(SQL_EXECUTE_NODE, state(PLAN_CURRENT_STEP, 2, SQL_GENERATE_OUTPUT, "SELECT 1"), CONFIG, 0L);

		verifyNoInteractions(artifactService);
	}

	@Test
	@SuppressWarnings("unchecked")
	void largeResult_isTruncatedButKeepsTheRowCount() {
		properties.getTurn().setResultMaxRows(2);
		recorder.before(SQL_EXECUTE_NODE, state(), CONFIG, 0L);
		recorder.after(SQL_EXECUTE_NODE, state(PLAN_CURRENT_STEP, 2, SQL_GENERATE_OUTPUT, "SELECT 1",
				SQL_EXECUTE_NODE_OUTPUT, Map.of("step_1", resultJson(3))), CONFIG, 0L);

		Map<String, Object> result = saved(ArtifactKind.RESULT, 1);
		assertEquals(3, result.get("rowCount"));
		assertEquals(2, ((List<?>) result.get("rows")).size());
		assertEquals(true, result.get("truncated"));
	}

	@Test
	void finalAnswer_isRecordedAndAbbreviated() {
		recorder.after(FEASIBILITY_ASSESSMENT_NODE, state(FINAL_ANSWER, "  " + "无".repeat(1200) + "  "), CONFIG, 0L);

		String text = (String) saved(ArtifactKind.ANSWER, 0).get("text");
		assertEquals(1000, text.length());
		assertTrue(text.endsWith("..."));
	}

	@Test
	void blankFinalAnswer_recordsNothing() {
		recorder.after(INTENT_RECOGNITION_NODE, state(FINAL_ANSWER, " "), CONFIG, 0L);
		recorder.after(FEASIBILITY_ASSESSMENT_NODE, state(), CONFIG, 0L);

		verifyNoInteractions(artifactService);
	}

	@Test
	void otherNodes_areIgnored() {
		recorder.after(QUERY_ENHANCE_NODE, state(FINAL_ANSWER, "x"), CONFIG, 0L);
		recorder.after(REPORT_GENERATOR_NODE, state(PLANNER_NODE_OUTPUT, PLAN_JSON), CONFIG, 0L);

		verifyNoInteractions(artifactService);
	}

	private static final String ENHANCE_JSON = """
			{"understanding":"在第 1 轮基础上加华东条件","canonical_query":"统计 2025 年华东地区各月销售额","expanded_queries":["a"],
			 "follow_up":{"based_on_turn":1,"changes":[{"type":"ADD_FILTER","value":"地区 = 华东"}],
			              "needs_new_data":false,"about_previous_result":false}}
			""";

	@Test
	@SuppressWarnings("unchecked")
	void queryEnhance_recordsQueryWithUnderstanding_andNoRouteWithoutDecision() throws Exception {
		// 从 checkpoint 恢复后是 Map，也要能转换
		Map<String, Object> output = MAPPER.readValue(ENHANCE_JSON, Map.class);

		recorder.after(QUERY_ENHANCE_NODE, state(QUERY_ENHANCE_NODE_OUTPUT, output), CONFIG, 0L);

		Map<String, Object> query = saved(ArtifactKind.QUERY, 0);
		assertEquals(List.of("resolvedQuery", "understanding"), List.copyOf(query.keySet()));
		assertEquals("统计 2025 年华东地区各月销售额", query.get("resolvedQuery"));
		assertEquals("在第 1 轮基础上加华东条件", query.get("understanding"));
		verify(artifactService, never()).save(any(), eq(ArtifactKind.ROUTE), anyInt(), any());
		verifyNoInteractions(turnService);
	}

	@Test
	void queryEnhance_withDecision_recordsRouteAndTurnLineage() throws Exception {
		QueryEnhanceOutputDTO output = MAPPER.readValue(ENHANCE_JSON, QueryEnhanceOutputDTO.class);
		FollowUpDecision decision = FollowUpRouter.decide(output.getFollowUp(),
				List.of(Map.of("turnNo", 1, "turnId", "turn-0", "reusable", true)), false, true);

		recorder.after(QUERY_ENHANCE_NODE,
				state(QUERY_ENHANCE_NODE_OUTPUT, output, FOLLOW_UP_DECISION, MAPPER.convertValue(decision, Map.class)),
				CONFIG, 0L);

		Map<String, Object> route = saved(ArtifactKind.ROUTE, 0);
		assertEquals("R-REFINE", route.get("rule"));
		assertEquals("REUSE", route.get("executed"));
		assertEquals(false, route.get("userForced"));
		// 类型和依据的轮次只存在 chat_turn 里
		assertTrue(!route.containsKey("type") && !route.containsKey("parentTurnId"));
		verify(turnService).recordFollowUp("turn-1", "turn-0", "REFINE");
	}

	@Test
	@SuppressWarnings("unchecked")
	void turnReuse_success_copiesTheRebuiltSchemaAndUpdatesTheRoute() throws Exception {
		FollowUpDecision decision = new FollowUpDecision();
		decision.setRule("R-REFINE");
		decision.setType("REFINE");
		decision.setParentTurnId("turn-0");
		decision.setExecuted("REUSE");
		decision.setReused(List.of("SCHEMA", "SQL#1"));

		recorder.after(TURN_REUSE_NODE, state(FOLLOW_UP_DECISION, decision, TABLE_RELATION_OUTPUT,
				MAPPER.readValue(SCHEMA_JSON, SchemaDTO.class), DB_DIALECT_TYPE, "mysql"), CONFIG, 0L);

		List<Map<String, Object>> tables = (List<Map<String, Object>>) saved(ArtifactKind.SCHEMA, 0).get("tables");
		assertEquals(2, tables.size());
		assertEquals(List.of("SCHEMA", "SQL#1"), saved(ArtifactKind.ROUTE, 0).get("reused"));
		verify(turnService).recordFollowUp("turn-1", "turn-0", "REFINE");
	}

	@Test
	void turnReuse_fallback_recordsTheReasonButNoSchema() {
		FollowUpDecision decision = new FollowUpDecision();
		decision.setType("REFINE");
		decision.setExecuted("FULL");
		decision.setFallback("无法还原第 1 轮的选表");

		recorder.after(TURN_REUSE_NODE, state(FOLLOW_UP_DECISION, decision), CONFIG, 0L);

		assertEquals("无法还原第 1 轮的选表", saved(ArtifactKind.ROUTE, 0).get("fallback"));
		verify(artifactService, never()).save(any(), eq(ArtifactKind.SCHEMA), anyInt(), any());
	}

	@Test
	void sqlGenerateFallback_updatesTheRoute_normalSqlDoesNot() {
		FollowUpDecision decision = new FollowUpDecision();
		decision.setType("REFINE");
		decision.setExecuted("FULL");
		decision.setFallback("复用的表不够：缺少退款金额");

		recorder.after(SQL_GENERATE_NODE, state(SQL_GENERATE_OUTPUT, "SELECT 1", FOLLOW_UP_DECISION, decision), CONFIG,
				0L);
		verifyNoInteractions(artifactService);

		recorder.after(SQL_GENERATE_NODE,
				state(SQL_GENERATE_OUTPUT, SCHEMA_INSUFFICIENT_MARKER, FOLLOW_UP_DECISION, decision), CONFIG, 0L);
		assertEquals("复用的表不够：缺少退款金额", saved(ArtifactKind.ROUTE, 0).get("fallback"));
	}

	@Test
	void queryEnhanceWithoutUnderstanding_stillRecordsResolvedQuery() throws Exception {
		QueryEnhanceOutputDTO output = MAPPER.readValue("{\"canonical_query\":\"q\",\"expanded_queries\":[\"a\"]}",
				QueryEnhanceOutputDTO.class);

		recorder.after(QUERY_ENHANCE_NODE, state(QUERY_ENHANCE_NODE_OUTPUT, output), CONFIG, 0L);

		Map<String, Object> query = saved(ArtifactKind.QUERY, 0);
		assertEquals("q", query.get("resolvedQuery"));
		assertEquals(null, query.get("understanding"));
	}

	@Test
	void tableRelation_recordsTheSelectionReason() throws Exception {
		SchemaDTO schema = MAPPER.readValue(SCHEMA_JSON, SchemaDTO.class);
		schema.setSelectionReason("trade_order 有支付金额，pay_refund 有退款金额");

		recorder.after(TABLE_RELATION_NODE, state(TABLE_RELATION_OUTPUT, schema), CONFIG, 0L);

		assertEquals("trade_order 有支付金额，pay_refund 有退款金额", saved(ArtifactKind.SCHEMA, 0).get("reason"));
	}

	@Test
	void evidenceRecall_recordsKnowledgeIdentifiers() {
		List<Map<String, Object>> items = List.of(Map.of("kind", "businessTerm", "id", 12L, "name", "GMV"));

		recorder.after(EVIDENCE_RECALL_NODE, state(EVIDENCE_ITEMS, items), CONFIG, 0L);

		assertEquals(items, saved(ArtifactKind.EVIDENCE, 0).get("items"));
	}

	@Test
	void evidenceRecallWithoutKnowledge_recordsNothing() {
		recorder.after(EVIDENCE_RECALL_NODE, state(EVIDENCE_ITEMS, List.of()), CONFIG, 0L);

		verifyNoInteractions(artifactService);
	}

	@Test
	void report_recordsTheConclusionAsAnswer() {
		String report = "$$$markdown-report## 结论\n2025 年 11 月华东 GMV 为 **567.89 万元**。\n环比增长 5%。\n\n## 明细\n| a |\n$$$/markdown-report";

		recorder.after(REPORT_GENERATOR_NODE, state(RESULT, report), CONFIG, 0L);

		assertEquals("2025 年 11 月华东 GMV 为 567.89 万元。 环比增长 5%。", saved(ArtifactKind.ANSWER, 0).get("text"));
	}

	@Test
	void conclusionFallsBackToTheFirstParagraph() {
		String report = "# 报告\n\n```echarts\n{}\n```\n| a | b |\n第一段结果。\n\n第二段。";

		assertEquals("第一段结果。", TurnArtifactRecorder.conclusionOf(report));
		assertEquals(null, TurnArtifactRecorder.conclusionOf("  "));
	}

	@Test
	void stopExplainAndSchemaRecall_recordTheirAnswer() {
		recorder.after(STOP_EXPLAIN_NODE, state(FINAL_ANSWER, "KMV 指什么？", STOP_REASON,
				Map.of("node", SCHEMA_RECALL_NODE, "reason", "NO_RELEVANT_TABLE")), CONFIG, 0L);

		Map<String, Object> answer = saved(ArtifactKind.ANSWER, 0);
		assertEquals("KMV 指什么？", answer.get("text"));
		assertEquals("NO_RELEVANT_TABLE", answer.get("stopReason"));
	}

	@Test
	void answersCarryWhyNothingWasQueried() {
		assertEquals("CHAT", TurnArtifactRecorder.stopReason(INTENT_RECOGNITION_NODE, Map.of(), "你好"));
		assertEquals("NEED_CLARIFICATION", TurnArtifactRecorder.stopReason(FEASIBILITY_ASSESSMENT_NODE,
				Map.of(FEASIBILITY_ASSESSMENT_NODE_OUTPUT, Map.of("requirementType", "NEED_CLARIFICATION")), "?"));
		assertEquals("DATASOURCE_NOT_INITIALIZED", TurnArtifactRecorder.stopReason(SCHEMA_RECALL_NODE, Map.of(),
				com.alibaba.cloud.ai.dataagent.workflow.node.SchemaRecallNode.NOT_INITIALIZED_ANSWER));
		assertEquals(null, TurnArtifactRecorder.stopReason(REPORT_GENERATOR_NODE, Map.of(), "x"));
	}

	@Test
	@SuppressWarnings("unchecked")
	void failedSqlAttemptsAreKeptPerStep_latestThree() {
		for (int i = 1; i <= 4; i++) {
			recorder
				.after(SEMANTIC_CONSISTENCY_NODE,
						state(PLAN_CURRENT_STEP, 2, SQL_GENERATE_OUTPUT, "SELECT " + i, SQL_REGENERATE_REASON,
								com.alibaba.cloud.ai.dataagent.dto.datasource.SqlRetryDto.semantic("应取月报口径")),
						CONFIG, 0L);
		}
		recorder.after(SQL_GUARD_NODE, state(PLAN_CURRENT_STEP, 2, SQL_GENERATE_OUTPUT, "SELECT 5",
				SQL_REGENERATE_REASON, com.alibaba.cloud.ai.dataagent.dto.datasource.SqlRetryDto.empty()), CONFIG, 0L);

		ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
		verify(artifactService, org.mockito.Mockito.times(4)).save(eq("turn-1"), eq(ArtifactKind.ATTEMPT), eq(2),
				payload.capture());
		List<Map<String, Object>> attempts = (List<Map<String, Object>>) ((Map<String, Object>) payload.getValue())
			.get("attempts");
		assertEquals(3, attempts.size());
		assertEquals("SELECT 2", attempts.get(0).get("sql"));
		assertEquals("SEMANTIC", attempts.get(2).get("kind"));
		assertEquals("应取月报口径", attempts.get(2).get("reason"));
	}

}
