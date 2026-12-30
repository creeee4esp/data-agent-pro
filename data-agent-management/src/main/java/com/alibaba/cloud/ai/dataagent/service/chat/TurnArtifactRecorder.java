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

import com.alibaba.cloud.ai.dataagent.dto.datasource.SqlRetryDto;
import com.alibaba.cloud.ai.dataagent.dto.planner.ExecutionStep;
import com.alibaba.cloud.ai.dataagent.dto.planner.Plan;
import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.TableDTO;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.enums.TextType;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.alibaba.cloud.ai.dataagent.util.MarkdownParserUtil;
import com.alibaba.cloud.ai.dataagent.workflow.node.SchemaRecallNode;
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
				case QUERY_ENHANCE_NODE -> {
					recordQueryAndRoute(turnId, state);
					// 追问时可能并进了上一轮的知识
					recordEvidence(turnId, state);
				}
				case RESULT_ANSWER_NODE -> {
					recordAnswer(turnId, nodeId, state);
					Object decisionRaw = state.get(FOLLOW_UP_DECISION);
					if (state.get(FINAL_ANSWER) == null && decisionRaw != null) {
						// 结果不够回答，改为重新查询：更新路线
						recordRoute(turnId, LENIENT.convertValue(decisionRaw, FollowUpDecision.class));
					}
				}
				case TURN_REUSE_NODE -> recordReuse(turnId, state);
				case TABLE_RELATION_NODE -> recordSchema(turnId, state);
				case PLANNER_NODE -> recordPlan(turnId, state);
				case SQL_EXECUTE_NODE -> {
					recordSqlStep(turnId, threadId(config), state);
					recordAttempt(turnId, state);
				}
				case SQL_GUARD_NODE, SEMANTIC_CONSISTENCY_NODE -> recordAttempt(turnId, state);
				case SQL_GENERATE_NODE -> recordSchemaFallback(turnId, state);
				case EVIDENCE_RECALL_NODE -> recordEvidence(turnId, state);
				case REPORT_GENERATOR_NODE -> recordConclusion(turnId, state);
				case INTENT_RECOGNITION_NODE, FEASIBILITY_ASSESSMENT_NODE, SCHEMA_RECALL_NODE, STOP_EXPLAIN_NODE ->
					recordAnswer(turnId, nodeId, state);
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

	/** 问题改写的结果：QUERY 每轮都写；有路线时写 ROUTE，并把依据的轮次和类型写进 chat_turn（spec 6.3、6.4） */
	private void recordQueryAndRoute(String turnId, Map<String, Object> state) {
		Object raw = state.get(QUERY_ENHANCE_NODE_OUTPUT);
		if (raw == null) {
			return;
		}
		QueryEnhanceOutputDTO output = LENIENT.convertValue(raw, QueryEnhanceOutputDTO.class);
		Map<String, Object> queryPayload = new LinkedHashMap<>();
		queryPayload.put("resolvedQuery", output.getCanonicalQuery());
		queryPayload.put("understanding",
				StringUtils.isBlank(output.getUnderstanding()) ? null : output.getUnderstanding().trim());
		artifactService.save(turnId, ArtifactKind.QUERY, 0, queryPayload);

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
		payload.put("reason", StringUtils.isBlank(schema.getSelectionReason()) ? null : schema.getSelectionReason());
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
		forgetAttempts(turnId, null);
		artifactService.save(turnId, ArtifactKind.PLAN, 0, payload);
	}

	private void recordSqlStep(String turnId, String threadId, Map<String, Object> state) throws Exception {
		Integer step = sqlStepBefore.remove(threadId);
		// 成功时 SqlExecuteNode 把步骤号加 1；没加说明这一步失败了，流程会回到 SQL 生成重试，这次不记录
		if (step == null || intValue(state.get(PLAN_CURRENT_STEP), step) != step + 1) {
			return;
		}
		// 这一步做成了：失败尝试已经写进产物，内存里的不再需要
		forgetAttempts(turnId, step);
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

	private void recordAnswer(String turnId, String nodeId, Map<String, Object> state) {
		Object answer = state.get(FINAL_ANSWER);
		if (answer == null || StringUtils.isBlank(answer.toString())) {
			return;
		}
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("text", StringUtils.abbreviate(answer.toString().trim(), ANSWER_MAX_CHARS));
		String stopReason = stopReason(nodeId, state, answer.toString());
		if (stopReason != null) {
			payload.put("stopReason", stopReason);
		}
		artifactService.save(turnId, ArtifactKind.ANSWER, 0, payload);
		// 这一轮到此结束
		forgetAttempts(turnId, null);
	}

	/**
	 * 没有查数就结束时的原因（spec 第 11 节）：闲聊、需要澄清、没有数据源、没初始化、统一结束步骤的原因代码。后台整理用它区分"缺知识"和"数据确实没有"
	 */
	static String stopReason(String nodeId, Map<String, Object> state, String answer) {
		switch (nodeId) {
			case INTENT_RECOGNITION_NODE:
				return "CHAT";
			case FEASIBILITY_ASSESSMENT_NODE: {
				Object output = state.get(FEASIBILITY_ASSESSMENT_NODE_OUTPUT);
				JsonNode node = output == null ? null : LENIENT.valueToTree(output);
				String type = node == null ? null : node.path("requirementType").asText(null);
				return StringUtils.defaultIfBlank(type, null);
			}
			case SCHEMA_RECALL_NODE:
				if (SchemaRecallNode.NO_DATASOURCE_ANSWER.equals(answer)) {
					return "NO_DATASOURCE";
				}
				return SchemaRecallNode.NOT_INITIALIZED_ANSWER.equals(answer) ? "DATASOURCE_NOT_INITIALIZED" : null;
			case STOP_EXPLAIN_NODE: {
				Object reason = state.get(STOP_REASON);
				Object code = reason instanceof Map<?, ?> map ? map.get("reason") : null;
				return code == null ? null : code.toString();
			}
			default:
				return null;
		}
	}

	static final int ATTEMPT_MAX = 3;

	static final int ATTEMPT_REASON_MAX_CHARS = 500;

	/** 每个"轮次#步骤"已经记下的失败尝试，按时间先后（只保留最近 3 次）。计划变了或者这一步成功后清掉 */
	private final Map<String, List<Map<String, Object>>> attempts = new ConcurrentHashMap<>();

	/**
	 * 一次失败的 SQL 尝试（spec 第 11 节）：安全校验、语义检查没通过，或者执行报错。写成这一步的 ATTEMPT 产物，内容是这一步到目前为止的失败尝试
	 */
	private void recordAttempt(String turnId, Map<String, Object> state) {
		Object raw = state.get(SQL_REGENERATE_REASON);
		if (raw == null) {
			return;
		}
		SqlRetryDto retry = LENIENT.convertValue(raw, SqlRetryDto.class);
		String kind = retry.guardFail() ? "GUARD"
				: retry.semanticFail() ? "SEMANTIC" : retry.sqlExecuteFail() ? "EXECUTE" : null;
		if (kind == null) {
			return;
		}
		int step = intValue(state.get(PLAN_CURRENT_STEP), 1);
		Object sql = state.get(SQL_GENERATE_OUTPUT);
		Map<String, Object> attempt = new LinkedHashMap<>();
		attempt.put("kind", kind);
		attempt.put("sql", sql == null ? null : MarkdownParserUtil.extractRawText(sql.toString()).trim());
		attempt.put("reason",
				StringUtils.abbreviate(StringUtils.defaultString(retry.reason()).trim(), ATTEMPT_REASON_MAX_CHARS));
		List<Map<String, Object>> list = attempts.compute(turnId + "#" + step, (key, existing) -> {
			List<Map<String, Object>> next = existing == null ? new ArrayList<>() : new ArrayList<>(existing);
			next.add(attempt);
			return next.size() > ATTEMPT_MAX ? new ArrayList<>(next.subList(next.size() - ATTEMPT_MAX, next.size()))
					: next;
		});
		artifactService.save(turnId, ArtifactKind.ATTEMPT, step, Map.of("attempts", list));
	}

	private void forgetAttempts(String turnId, Integer step) {
		if (step == null) {
			attempts.keySet().removeIf(key -> key.startsWith(turnId + "#"));
		}
		else {
			attempts.remove(turnId + "#" + step);
		}
	}

	/** 这一轮召回到的知识（spec 4.1）：只存标识；没召回到时不写 */
	private void recordEvidence(String turnId, Map<String, Object> state) {
		Object items = state.get(EVIDENCE_ITEMS);
		if (!(items instanceof List<?> list) || list.isEmpty()) {
			return;
		}
		artifactService.save(turnId, ArtifactKind.EVIDENCE, 0, Map.of("items", list));
	}

	/** 报告开头的结论记为这一轮的回复（spec 4.2） */
	private void recordConclusion(String turnId, Map<String, Object> state) {
		Object report = state.get(RESULT);
		String conclusion = report == null ? null : conclusionOf(report.toString());
		if (StringUtils.isBlank(conclusion)) {
			forgetAttempts(turnId, null);
			return;
		}
		artifactService.save(turnId, ArtifactKind.ANSWER, 0,
				Map.of("text", StringUtils.abbreviate(conclusion, ANSWER_MAX_CHARS)));
		forgetAttempts(turnId, null);
	}

	/**
	 * 从报告 Markdown 里取结论：第一个"结论"标题到下一个标题之间的文字；没有这个标题时取第一个普通段落。去掉代码块、表格和 Markdown 标记。
	 */
	static String conclusionOf(String markdown) {
		if (StringUtils.isBlank(markdown)) {
			return null;
		}
		List<String> lines = new ArrayList<>();
		boolean inCode = false;
		// 报告流里带着 markdown 报告的起止标记，可能和第一行、最后一行连在一起
		String body = markdown.replace(TextType.MARK_DOWN.getStartSign(), "\n")
			.replace(TextType.MARK_DOWN.getEndSign(), "\n");
		for (String line : body.split("\\R")) {
			if (line.strip().startsWith("```")) {
				inCode = !inCode;
				continue;
			}
			if (!inCode) {
				lines.add(line.strip());
			}
		}
		StringBuilder section = new StringBuilder();
		boolean inConclusion = false;
		for (String line : lines) {
			if (line.startsWith("#")) {
				if (inConclusion) {
					break;
				}
				inConclusion = line.replaceFirst("^#+", "").strip().startsWith("结论");
				continue;
			}
			if (inConclusion && !line.isEmpty() && !line.startsWith("|")) {
				section.append(section.length() == 0 ? "" : " ").append(line);
			}
		}
		if (section.length() == 0) {
			for (String line : lines) {
				if (line.isEmpty()) {
					if (section.length() > 0) {
						break;
					}
					continue;
				}
				if (line.startsWith("#") || line.startsWith("|") || line.startsWith(">")) {
					continue;
				}
				section.append(section.length() == 0 ? "" : " ").append(line);
			}
		}
		String text = section.toString()
			.replaceAll("^[-*+]\\s+", "")
			.replaceAll("\\s[-*+]\\s+", " ")
			.replace("**", "")
			.replace("`", "")
			.strip();
		return text.isEmpty() ? null : text;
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
