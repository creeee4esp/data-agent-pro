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

import com.alibaba.cloud.ai.dataagent.dto.planner.ExecutionStep;
import com.alibaba.cloud.ai.dataagent.dto.planner.Plan;
import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.TableDTO;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.alibaba.cloud.ai.dataagent.util.MarkdownParserUtil;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Component;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 把每轮最终采用的选表、计划、每步的 SQL 和结果、回复写成产物（spec 5.3）。
 * <p>
 * 作为图生命周期监听器注册，节点代码不感知持久化。只能在节点执行完时读状态，不能等运行结束：报告节点会把中间结果清空。 状态里没有
 * TURN_ID（非流式接口）时什么都不做；出错只记日志。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TurnArtifactRecorder implements GraphLifecycleListener {

	private static final int ANSWER_MAX_CHARS = 1000;

	/** 选表结果从 checkpoint 恢复后可能是 Map，转换时忽略未知字段 */
	private static final ObjectMapper LENIENT = JsonUtil.getObjectMapper()
		.copy()
		.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

	/** 和 PlanProcessUtil 一样用 BeanOutputConverter 解析计划，能处理模型输出里的代码块 */
	private static final BeanOutputConverter<Plan> PLAN_CONVERTER = new BeanOutputConverter<>(Plan.class);

	private final TurnArtifactService artifactService;

	private final TurnService turnService;

	private final DataAgentProperties properties;

	/** SQL_EXECUTE_NODE 执行前的计划步骤号（按 threadId）。执行完步骤号加了 1 才说明这一步成功了 */
	private final Map<String, Integer> sqlStepBefore = new ConcurrentHashMap<>();

	@Override
	public void before(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
		if (SQL_EXECUTE_NODE.equals(nodeId) && turnId(state) != null) {
			sqlStepBefore.put(threadId(config), intValue(state.get(PLAN_CURRENT_STEP), 1));
		}
	}

	@Override
	public void after(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
		String turnId = turnId(state);
		if (turnId == null) {
			return;
		}
		try {
			switch (nodeId) {
				case QUERY_ENHANCE_NODE -> recordFrameAndRoute(turnId, state);
				case TURN_REUSE_NODE -> recordReuse(turnId, state);
				case TABLE_RELATION_NODE -> recordSchema(turnId, state);
				case PLANNER_NODE -> recordPlan(turnId, state);
				case SQL_EXECUTE_NODE -> recordSqlStep(turnId, threadId(config), state);
				case SQL_GENERATE_NODE -> recordSchemaFallback(turnId, state);
				case INTENT_RECOGNITION_NODE, FEASIBILITY_ASSESSMENT_NODE -> recordAnswer(turnId, state);
				default -> {
				}
			}
		}
		catch (Exception e) {
			log.warn("Failed to record artifact of node {} for turn {}", nodeId, turnId, e);
		}
	}

	@Override
	public void onError(String nodeId, Map<String, Object> state, Throwable ex, RunnableConfig config) {
		if (SQL_EXECUTE_NODE.equals(nodeId)) {
			sqlStepBefore.remove(threadId(config));
		}
	}

	/** 问题改写的结果：FRAME 每轮都写；有路线时写 ROUTE，并把依据的轮次和类型写进 chat_turn（spec 6.3、6.4） */
	private void recordFrameAndRoute(String turnId, Map<String, Object> state) {
		Object raw = state.get(QUERY_ENHANCE_NODE_OUTPUT);
		if (raw == null) {
			return;
		}
		QueryEnhanceOutputDTO output = LENIENT.convertValue(raw, QueryEnhanceOutputDTO.class);
		QueryEnhanceOutputDTO.Frame frame = output.getFrame();
		Map<String, Object> framePayload = new LinkedHashMap<>();
		framePayload.put("resolvedQuery", output.getCanonicalQuery());
		framePayload.put("metrics", frame == null ? List.of() : nullToEmpty(frame.getMetrics()));
		framePayload.put("dimensions", frame == null ? List.of() : nullToEmpty(frame.getDimensions()));
		framePayload.put("filters", frame == null ? List.of() : nullToEmpty(frame.getFilters()));
		QueryEnhanceOutputDTO.TimeRange range = frame == null ? null : frame.getTimeRange();
		Map<String, Object> timeRange = null;
		if (range != null) {
			timeRange = new LinkedHashMap<>();
			timeRange.put("from", range.getFrom());
			timeRange.put("to", range.getTo());
		}
		framePayload.put("timeRange", timeRange);
		framePayload.put("compareTo", frame == null ? null : frame.getCompareTo());
		artifactService.save(turnId, ArtifactKind.FRAME, 0, framePayload);

		Object decisionRaw = state.get(FOLLOW_UP_DECISION);
		if (decisionRaw != null) {
			recordRoute(turnId, LENIENT.convertValue(decisionRaw, FollowUpDecision.class));
		}
	}

	/**
	 * 复用节点执行完：路线更新了（沿用了什么、或者改为完整流程的原因）；还原成功时把这次生成的选表写成本轮的 SCHEMA（规则 5：复制，不引用）
	 */
	private void recordReuse(String turnId, Map<String, Object> state) {
		Object decisionRaw = state.get(FOLLOW_UP_DECISION);
		if (decisionRaw == null) {
			return;
		}
		FollowUpDecision decision = LENIENT.convertValue(decisionRaw, FollowUpDecision.class);
		if (decision.isReuse()) {
			recordSchema(turnId, state);
		}
		recordRoute(turnId, decision);
	}

	/** SQL 生成发现沿用的表不够、改走完整流程：更新 ROUTE（spec 6.6） */
	private void recordSchemaFallback(String turnId, Map<String, Object> state) {
		Object decisionRaw = state.get(FOLLOW_UP_DECISION);
		if (SCHEMA_INSUFFICIENT_MARKER.equals(state.get(SQL_GENERATE_OUTPUT)) && decisionRaw != null) {
			recordRoute(turnId, LENIENT.convertValue(decisionRaw, FollowUpDecision.class));
		}
	}

	private void recordRoute(String turnId, FollowUpDecision decision) {
		artifactService.save(turnId, ArtifactKind.ROUTE, 0, decision.toRoutePayload());
		turnService.recordFollowUp(turnId, decision.getParentTurnId(), decision.getType());
	}

	private static List<String> nullToEmpty(List<String> values) {
		return values == null ? List.of() : values;
	}

	private void recordSchema(String turnId, Map<String, Object> state) {
		Object relation = state.get(TABLE_RELATION_OUTPUT);
		if (relation == null) {
			// 选表失败（会重试或结束），没有可记录的
			return;
		}
		SchemaDTO schema = LENIENT.convertValue(relation, SchemaDTO.class);
		List<Map<String, Object>> tables = new ArrayList<>();
		if (schema.getTable() != null) {
			for (TableDTO table : schema.getTable()) {
				List<String> columns = new ArrayList<>();
				if (table.getColumn() != null) {
					table.getColumn().forEach(column -> columns.add(column.getName()));
				}
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("name", table.getName());
				row.put("columns", columns);
				tables.add(row);
			}
		}
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("dialect", state.get(DB_DIALECT_TYPE));
		payload.put("tables", tables);
		// 不存完整的 TABLE_RELATION_OUTPUT 和语义模型提示：复用时按表名从当前的表结构和语义模型重新生成，内容是新的，也不用重复存样例值
		artifactService.save(turnId, ArtifactKind.SCHEMA, 0, payload);
	}

	private void recordPlan(String turnId, Map<String, Object> state) {
		Plan plan = parsePlan(state);
		if (plan == null) {
			return;
		}
		List<Map<String, Object>> steps = new ArrayList<>();
		if (plan.getExecutionPlan() != null) {
			for (ExecutionStep step : plan.getExecutionPlan()) {
				Map<String, Object> row = new LinkedHashMap<>();
				row.put("step", step.getStep());
				row.put("tool", step.getToolToUse());
				row.put("instruction", instruction(step));
				steps.add(row);
			}
		}
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("thoughtProcess", plan.getThoughtProcess());
		payload.put("steps", steps);
		// 计划变了，旧计划的步骤产物作废；之后执行的步骤会重新写入（spec 规则 3）
		artifactService.clearSteps(turnId);
		artifactService.save(turnId, ArtifactKind.PLAN, 0, payload);
	}

	private void recordSqlStep(String turnId, String threadId, Map<String, Object> state) throws Exception {
		Integer step = sqlStepBefore.remove(threadId);
		// 成功时 SqlExecuteNode 把步骤号加 1；没加说明这一步失败了，流程会回到 SQL 生成重试，这次不记录
		if (step == null || intValue(state.get(PLAN_CURRENT_STEP), step) != step + 1) {
			return;
		}
		Object sql = state.get(SQL_GENERATE_OUTPUT);
		Map<String, Object> sqlPayload = new LinkedHashMap<>();
		sqlPayload.put("instruction", instructionOfStep(state, step));
		sqlPayload.put("sql", sql == null ? null : MarkdownParserUtil.extractRawText(sql.toString()).trim());
		artifactService.save(turnId, ArtifactKind.SQL, step, sqlPayload);

		Object results = state.get(SQL_EXECUTE_NODE_OUTPUT);
		Object json = results instanceof Map<?, ?> map ? map.get("step_" + step) : null;
		if (json != null) {
			artifactService.save(turnId, ArtifactKind.RESULT, step,
					resultPayload(JsonUtil.getObjectMapper().readTree(json.toString())));
		}
	}

	private void recordAnswer(String turnId, Map<String, Object> state) {
		Object answer = state.get(FINAL_ANSWER);
		if (answer == null || StringUtils.isBlank(answer.toString())) {
			return;
		}
		artifactService.save(turnId, ArtifactKind.ANSWER, 0,
				Map.of("text", StringUtils.abbreviate(answer.toString().trim(), ANSWER_MAX_CHARS)));
	}

	/** ResultSetBO 的 JSON（column、data）转成按列顺序的行，最多 turn.result-max-rows 行。 */
	private Map<String, Object> resultPayload(JsonNode resultSet) {
		List<String> columns = new ArrayList<>();
		resultSet.path("column").forEach(column -> columns.add(column.asText()));
		JsonNode data = resultSet.path("data");
		int maxRows = properties.getTurn().getResultMaxRows();
		List<List<String>> rows = new ArrayList<>();
		for (int i = 0; i < data.size() && i < maxRows; i++) {
			JsonNode row = data.get(i);
			List<String> values = new ArrayList<>(columns.size());
			for (String column : columns) {
				JsonNode value = row.get(column);
				values.add(value == null || value.isNull() ? null : value.asText());
			}
			rows.add(values);
		}
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("columns", columns);
		payload.put("rowCount", data.size());
		payload.put("rows", rows);
		payload.put("truncated", data.size() > rows.size());
		return payload;
	}

	private static Plan parsePlan(Map<String, Object> state) {
		Object raw = state.get(PLANNER_NODE_OUTPUT);
		if (raw == null || StringUtils.isBlank(raw.toString())) {
			return null;
		}
		// 解析失败会抛出，由 after() 记 warn；计划校验失败时 PLANNER 会重跑，重跑后的计划再写入
		return PLAN_CONVERTER.convert(raw.toString());
	}

	private static String instructionOfStep(Map<String, Object> state, int stepNo) {
		Plan plan = parsePlan(state);
		if (plan == null || plan.getExecutionPlan() == null) {
			return null;
		}
		for (ExecutionStep step : plan.getExecutionPlan()) {
			if (step.getStep() == stepNo) {
				return instruction(step);
			}
		}
		return null;
	}

	private static String instruction(ExecutionStep step) {
		return step.getToolParameters() == null ? null : step.getToolParameters().getInstruction();
	}

	private static String turnId(Map<String, Object> state) {
		Object value = state == null ? null : state.get(TURN_ID);
		return value == null ? null : value.toString();
	}

	private static String threadId(RunnableConfig config) {
		return config == null ? "" : config.threadId().orElse("");
	}

	private static int intValue(Object value, int defaultValue) {
		return value instanceof Number number ? number.intValue() : defaultValue;
	}

}
