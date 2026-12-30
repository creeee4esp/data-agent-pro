/*
 * Copyright 2024-2026 the original author or authors.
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

import com.alibaba.cloud.ai.dataagent.dto.planner.ExecutionStep;
import com.alibaba.cloud.ai.dataagent.enums.TextType;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.util.PlanProcessUtil;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.dto.datasource.SqlRetryDto;
import com.alibaba.cloud.ai.dataagent.dto.prompt.SqlGenerationDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.service.nl2sql.Nl2SqlService;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;
import static com.alibaba.cloud.ai.dataagent.util.PlanProcessUtil.getCurrentExecutionStepInstruction;

/**
 * Enhanced SQL generation node that handles SQL query regeneration with advanced
 * optimization features. This node is responsible for: - Multi-round SQL optimization and
 * refinement - Syntax validation and security analysis - Performance optimization and
 * intelligent caching - Handling execution exceptions and semantic consistency failures -
 * Managing retry logic with schema advice - Providing streaming feedback during
 * regeneration process
 *
 * @author zhangshenghang
 */
@Slf4j
@Component
@AllArgsConstructor
public class SqlGenerateNode implements NodeAction {

	private static final int PREVIOUS_RESULTS_MAX_CHARS = 8_000;

	/** 复用的表不够时，模型代替 SQL 输出的前缀 */
	static final String SCHEMA_INSUFFICIENT_PREFIX = "SCHEMA_INSUFFICIENT";

	private final Nl2SqlService nl2SqlService;

	private final DataAgentProperties properties;

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		// 判断是否达到最大尝试次数
		int count = state.value(SQL_GENERATE_COUNT, 0);
		String followUpBase = StateUtil.getStringValue(state, FOLLOW_UP_BASE, "");
		if (count >= properties.getMaxSqlRetryCount()) {
			ExecutionStep executionStep = PlanProcessUtil.getCurrentExecutionStep(state);
			String sqlGenerateOutput = String.format("步骤[%d]中，SQL次数生成超限，最大尝试次数：%d，已尝试次数:%d，该步骤内容: \n %s",
					executionStep.getStep(), properties.getMaxSqlRetryCount(), count,
					executionStep.getToolParameters().getInstruction());
			log.error("SQL generation failed, reason: {}", sqlGenerateOutput);
			if (StringUtils.isNotBlank(followUpBase)) {
				// 复用的轮次：可能是沿用的表不够，改走一次完整流程，而不是结束（spec 6.6）
				Map<String, Object> fallback = schemaFallback(state, "SQL 生成次数用完，沿用的表可能不够");
				Flux<ChatResponse> preFlux = Flux.just(ChatResponseUtil.createResponse(sqlGenerateOutput),
						ChatResponseUtil.createResponse("\n沿用的表可能不够，改为完整分析。"));
				return Map.of(SQL_GENERATE_OUTPUT, FluxUtil.createStreamingGeneratorWithMessages(this.getClass(), state,
						"正在进行重试评估...", "重试评估完成！", retryOutput -> fallback, preFlux));
			}
			Flux<ChatResponse> preFlux = Flux.just(ChatResponseUtil.createResponse(sqlGenerateOutput));
			Map<String, Object> stop = StopReasons.of(SQL_GENERATE_NODE, StopReasons.SQL_RETRY_EXHAUSTED, stopDetail(
					executionStep.getStep(), executionStep.getToolParameters().getInstruction(),
					StateUtil.getObjectValue(state, SQL_REGENERATE_REASON, SqlRetryDto.class, SqlRetryDto.empty())));
			Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGeneratorWithMessages(
					this.getClass(), state, "正在进行重试评估...", "重试评估完成！", retryOutput -> Map.of(SQL_GENERATE_OUTPUT,
							StateGraph.END, SQL_GENERATE_COUNT, 0, STOP_REASON, stop),
					preFlux);
			// reset the sql generate count
			return Map.of(SQL_GENERATE_OUTPUT, generator);
		}

		// 获取planner分配的当前执行步骤的sql任务要求，每个步骤的sql任务是不同的。
		// 不要拿 user query 这个总体的大任务。
		String promptForSql = getCurrentExecutionStepInstruction(state);

		// 准备生成SQL
		String displayMessage;
		Flux<String> sqlFlux;
		SqlRetryDto retryDto = StateUtil.getObjectValue(state, SQL_REGENERATE_REASON, SqlRetryDto.class,
				SqlRetryDto.empty());
		String failedSql = StateUtil.getStringValue(state, SQL_GENERATE_OUTPUT, "");

		if (retryDto.guardFail()) {
			displayMessage = "上次SQL未通过安全校验，重新生成SQL...";
			sqlFlux = handleRetryGenerateSql(state, failedSql, retryDto.reason(), promptForSql);
		}
		else if (retryDto.sqlExecuteFail()) {
			displayMessage = "检测到SQL执行异常，开始重新生成SQL...";
			sqlFlux = handleRetryGenerateSql(state, failedSql, retryDto.reason(), promptForSql);
		}
		else if (retryDto.semanticFail()) {
			displayMessage = "语义一致性校验未通过，开始重新生成SQL...";
			sqlFlux = handleRetryGenerateSql(state, failedSql, retryDto.reason(), promptForSql);
		}
		else {
			displayMessage = "开始生成SQL...";
			sqlFlux = handleGenerateSql(state, promptForSql);
		}

		// 准备返回结果，同时需要清除一些状态数据
		Map<String, Object> result = new HashMap<>(Map.of(SQL_GENERATE_OUTPUT, StateGraph.END, SQL_GENERATE_COUNT,
				count + 1, SQL_REGENERATE_REASON, SqlRetryDto.empty()));

		// Create display flux for user experience only
		StringBuilder sqlCollector = new StringBuilder();
		Flux<ChatResponse> preFlux = Flux.just(ChatResponseUtil.createResponse(displayMessage),
				ChatResponseUtil.createPureResponse(TextType.SQL.getStartSign()));
		Flux<ChatResponse> displayFlux = preFlux
			.concatWith(sqlFlux.doOnNext(sqlCollector::append).map(ChatResponseUtil::createPureResponse))
			.concatWith(Flux.defer(() -> {
				String generatedSql = nl2SqlService.sqlTrim(sqlCollector.toString());
				String completionMessage = schemaMissing(followUpBase, generatedSql) != null ? "沿用的表不够，改为完整分析。"
						: isUnchangedExecutionRetry(retryDto, failedSql, generatedSql)
								? "SQL 修复结果与失败 SQL 相同，已停止重试，避免重复执行。" : "SQL生成完成，准备执行";
				return Flux.just(ChatResponseUtil.createPureResponse(TextType.SQL.getEndSign()),
						ChatResponseUtil.createResponse(completionMessage));
			}));

		Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGeneratorWithMessages(this.getClass(),
				state, v -> {
					String sql = nl2SqlService.sqlTrim(sqlCollector.toString());
					String missing = schemaMissing(followUpBase, sql);
					if (missing != null) {
						log.info("Reused schema is insufficient ({}), falling back to the full flow", missing);
						return schemaFallback(state, missing);
					}
					if (isUnchangedExecutionRetry(retryDto, failedSql, sql)) {
						log.warn("Regenerated SQL is unchanged after execution failure; stopping retry loop");
						result.put(SQL_GENERATE_OUTPUT, StateGraph.END);
						result.put(STOP_REASON, StopReasons.of(SQL_GENERATE_NODE, StopReasons.SQL_RETRY_UNCHANGED,
								stopDetail(PlanProcessUtil.getCurrentStepNumber(state), promptForSql, retryDto)));
					}
					else {
						result.put(SQL_GENERATE_OUTPUT, sql);
					}
					return result;
				}, displayFlux);

		return Map.of(SQL_GENERATE_OUTPUT, generator);
	}

	/** 复用时允许模型说表不够（spec 6.6）；不复用时为空 */
	static String sqlFollowUpBase(String followUpBase) {
		if (StringUtils.isBlank(followUpBase)) {
			return "";
		}
		return followUpBase.strip() + "\n本轮沿用的是之前轮次的表。如果 Schema 中缺少完成当前步骤所需的表或列，不要猜测，也不要输出 SQL，只输出一行：\n"
				+ SCHEMA_INSUFFICIENT_PREFIX + ": <缺少什么数据>";
	}

	/**
	 * 复用的轮次里，模型说表不够时返回缺少什么；否则返回 null。没有 FOLLOW_UP_BASE 时不认这个输出（每轮最多兜底一次）
	 */
	static String schemaMissing(String followUpBase, String output) {
		if (StringUtils.isBlank(followUpBase) || output == null) {
			return null;
		}
		String text = output.strip();
		if (!text.startsWith(SCHEMA_INSUFFICIENT_PREFIX)) {
			return null;
		}
		String reason = StringUtils.stripStart(text.substring(SCHEMA_INSUFFICIENT_PREFIX.length()), ":： ").strip();
		return StringUtils.defaultIfBlank(reason, "复用的表缺少所需的数据");
	}

	/**
	 * 兜底（spec 6.6）：回到表召回走完整流程。清空 FOLLOW_UP_BASE（所以每轮最多一次）、重置生成次数和计划进度，把缺少什么交给选表节点，并更新路线
	 */
	private Map<String, Object> schemaFallback(OverAllState state, String missing) {
		FollowUpDecision decision = StateUtil.getObjectValue(state, FOLLOW_UP_DECISION, FollowUpDecision.class,
				(FollowUpDecision) null);
		if (decision == null) {
			decision = new FollowUpDecision();
		}
		decision.setExecuted(FollowUpDecision.EXECUTED_FULL);
		decision.setFallback("复用的表不够：" + missing);
		Map<String, Object> result = new HashMap<>();
		result.put(SQL_GENERATE_OUTPUT, SCHEMA_INSUFFICIENT_MARKER);
		result.put(SQL_GENERATE_SCHEMA_MISSING_ADVICE, missing);
		result.put(SQL_GENERATE_COUNT, 0);
		result.put(SQL_REGENERATE_REASON, SqlRetryDto.empty());
		result.put(FOLLOW_UP_BASE, "");
		result.put(FOLLOW_UP_DECISION, decision);
		// 完整流程会重新规划，从第 1 步开始
		result.put(PLAN_CURRENT_STEP, 1);
		result.put(SQL_EXECUTE_NODE_OUTPUT, new HashMap<String, String>());
		return result;
	}

	/** 交给"说明原因"节点的细节：哪一步、要做什么、最后一次为什么失败 */
	static String stopDetail(int step, String instruction, SqlRetryDto lastFailure) {
		StringBuilder detail = new StringBuilder();
		detail.append("第 ").append(step).append(" 步：").append(StringUtils.defaultString(instruction).strip());
		if (lastFailure != null && StringUtils.isNotBlank(lastFailure.reason())) {
			String kind = lastFailure.guardFail() ? "安全校验未通过"
					: lastFailure.semanticFail() ? "语义检查未通过" : lastFailure.sqlExecuteFail() ? "执行报错" : "失败";
			detail.append("\n最后一次").append(kind).append("：").append(lastFailure.reason().strip());
		}
		return detail.toString();
	}

	private boolean isUnchangedExecutionRetry(SqlRetryDto retryDto, String failedSql, String generatedSql) {
		return (retryDto.sqlExecuteFail() || retryDto.guardFail()) && StringUtils.isNotBlank(failedSql)
				&& StringUtils.isNotBlank(generatedSql) && normalizeSql(failedSql).equals(normalizeSql(generatedSql));
	}

	private String normalizeSql(String sql) {
		String normalized = StringUtils.defaultString(sql).strip();
		while (normalized.endsWith(";")) {
			normalized = normalized.substring(0, normalized.length() - 1).stripTrailing();
		}
		return normalized;
	}

	private Flux<String> handleRetryGenerateSql(OverAllState state, String originalSql, String errorMsg,
			String executionDescription) {
		String evidence = StateUtil.getStringValue(state, EVIDENCE);
		SchemaDTO schemaDTO = StateUtil.getObjectValue(state, TABLE_RELATION_OUTPUT, SchemaDTO.class);
		String userQuery = StateUtil.getCanonicalQuery(state);
		String dialect = StateUtil.getStringValue(state, DB_DIALECT_TYPE);
		String previousStepResults = buildPreviousStepResults(state);

		SqlGenerationDTO sqlGenerationDTO = SqlGenerationDTO.builder()
			.evidence(evidence)
			.query(userQuery)
			.schemaDTO(schemaDTO)
			.previousStepResults(previousStepResults)
			.sql(originalSql)
			.exceptionMessage(errorMsg)
			.executionDescription(executionDescription)
			.dialect(dialect)
			.userSteering(StateUtil.getSteeringTexts(state))
			.followUpBase(sqlFollowUpBase(StateUtil.getStringValue(state, FOLLOW_UP_BASE, "")))
			.build();

		return nl2SqlService.generateSql(sqlGenerationDTO);
	}

	private Flux<String> handleGenerateSql(OverAllState state, String executionDescription) {
		return handleRetryGenerateSql(state, null, null, executionDescription);
	}

	@SuppressWarnings("unchecked")
	private String buildPreviousStepResults(OverAllState state) {
		int currentStep = PlanProcessUtil.getCurrentStepNumber(state);
		if (currentStep <= 1) {
			return "无";
		}

		Map<String, String> executionResults = StateUtil.getObjectValue(state, SQL_EXECUTE_NODE_OUTPUT, Map.class,
				new HashMap<>());
		StringBuilder context = new StringBuilder();
		for (int step = 1; step < currentStep; step++) {
			String stepKey = "step_" + step;
			String stepResult = executionResults.get(stepKey);
			if (StringUtils.isBlank(stepResult)) {
				continue;
			}

			String section = stepKey + ":\n" + stepResult.trim() + "\n";
			int remaining = PREVIOUS_RESULTS_MAX_CHARS - context.length();
			if (section.length() > remaining) {
				context.append(section, 0, Math.max(remaining, 0)).append("\n...(历史结果已截断)");
				break;
			}
			context.append(section);
		}
		return context.isEmpty() ? "无" : context.toString().trim();
	}

}
