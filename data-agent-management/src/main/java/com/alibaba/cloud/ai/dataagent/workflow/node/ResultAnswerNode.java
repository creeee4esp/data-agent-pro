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

import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.prompt.PromptConstant;
import com.alibaba.cloud.ai.dataagent.prompt.PromptHelper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpRouter;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;

/**
 * 只问之前某一轮的结果时，用那一轮保存的结果行直接回答，不重新查数（docs/specs/2026-12-30-follow-up-reuse-v2-spec.md）。
 * 模型说结果不够（NEED_REQUERY）、模型调用失败或者取不到那一轮的结果时，按"修改"处理：能沿用表就沿用，否则走完整流程。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ResultAnswerNode implements NodeAction {

	static final String NEED_REQUERY = "NEED_REQUERY";

	private final LlmService llmService;

	private final TurnHistory turnHistory;

	private final DataAgentProperties properties;

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		FollowUpDecision decision = StateUtil.getObjectValue(state, FOLLOW_UP_DECISION, FollowUpDecision.class,
				(FollowUpDecision) null);
		TurnHistory.Entry parent = decision == null || decision.getParentTurnId() == null ? null
				: turnHistory.find(decision.getParentTurnId());
		String results = parent == null ? "" : results(parent);

		Flux<ChatResponse> answerFlux;
		if (results.isEmpty()) {
			answerFlux = Flux.empty();
		}
		else {
			Map<String, Object> params = new HashMap<>();
			params.put("multi_turn", StateUtil.getStringValue(state, MULTI_TURN_CONTEXT, "(无)"));
			params.put("turn_no", parent.turn().getTurnNo());
			params.put("results", results);
			params.put("question", StateUtil.getStringValue(state, INPUT_KEY, ""));
			String prompt = PromptHelper.appendSteering(PromptConstant.getResultAnswerPromptTemplate().render(params),
					StateUtil.getSteeringTexts(state));
			answerFlux = llmService.callUser(prompt).onErrorResume(e -> {
				log.warn("Result answer failed, querying again", e);
				return Flux.empty();
			});
		}

		List<Map<String, Object>> turns = turnIndex(state);
		Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGeneratorWithMessages(this.getClass(),
				state, "根据上一轮的结果回答...\n", null, text -> {
					Map<String, Object> result = new HashMap<>();
					String answer = StringUtils.strip(text);
					if (StringUtils.isNotBlank(answer) && !answer.startsWith(NEED_REQUERY)) {
						result.put(FINAL_ANSWER, answer);
						return result;
					}
					result.put(FOLLOW_UP_DECISION, requery(decision, turns, properties.getFollowUp().isReuseEnabled()));
					return result;
				}, answerFlux);
		return Map.of(FINAL_ANSWER, generator);
	}

	/** 结果不够回答：按"修改"处理，能沿用那一轮的表就沿用 */
	static FollowUpDecision requery(FollowUpDecision decision, List<Map<String, Object>> turns, boolean reuseEnabled) {
		FollowUpDecision next = decision == null ? new FollowUpDecision() : decision;
		Map<String, Object> base = FollowUpRouter.findTurn(turns, next.getBasedOnTurn());
		if (base == null) {
			next.setExecuted(FollowUpDecision.EXECUTED_FULL);
		}
		else {
			FollowUpRouter.refineOrFull(next, base, next.getBasedOnTurn(), reuseEnabled);
		}
		if (next.getFallback() == null) {
			next.setFallback("第 " + next.getBasedOnTurn() + " 轮保存的结果不够回答，重新查询");
		}
		return next;
	}

	/** 那一轮每一步的指令、SQL 和保存的结果行（最多 turn.result-max-rows 行） */
	private String results(TurnHistory.Entry parent) {
		List<String> blocks = new ArrayList<>();
		Map<Integer, JsonNode> sqls = parent.steps(ArtifactKind.SQL);
		parent.steps(ArtifactKind.RESULT).forEach((step, result) -> {
			StringBuilder block = new StringBuilder("第 ").append(step).append(" 步");
			JsonNode sql = sqls.get(step);
			if (sql != null) {
				block.append("：")
					.append(sql.path("instruction").asText(""))
					.append("\nSQL：")
					.append(sql.path("sql").asText(""));
			}
			List<String> columns = new ArrayList<>();
			result.path("columns").forEach(c -> columns.add(c.asText()));
			block.append("\n").append(String.join(" | ", columns));
			result.path("rows").forEach(row -> {
				List<String> values = new ArrayList<>();
				row.forEach(v -> values.add(v.isNull() ? "NULL" : v.asText()));
				block.append("\n").append(String.join(" | ", values));
			});
			int rowCount = result.path("rowCount").asInt();
			int shown = result.path("rows").size();
			block.append("\n（共 ").append(rowCount).append(" 行");
			if (shown < rowCount) {
				block.append("，只保存了前 ").append(shown).append(" 行");
			}
			block.append("）");
			blocks.add(block.toString());
		});
		return String.join("\n\n", blocks);
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> turnIndex(OverAllState state) {
		Object value = state.value(FOLLOW_UP_TURNS).orElse(null);
		return value instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
	}

}
