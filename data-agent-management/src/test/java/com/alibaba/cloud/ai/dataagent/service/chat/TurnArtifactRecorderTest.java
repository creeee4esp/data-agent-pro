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

import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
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

	private TurnArtifactRecorder recorder;

	@BeforeEach
	void setUp() {
		artifactService = mock(TurnArtifactService.class);
		properties = new DataAgentProperties();
		recorder = new TurnArtifactRecorder(artifactService, properties);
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
		assertEquals(List.of("dialect", "tables"), List.copyOf(payload.keySet()));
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

}
