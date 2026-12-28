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

import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.enums.TextType;
import com.alibaba.cloud.ai.dataagent.util.*;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.alibaba.cloud.ai.dataagent.prompt.PromptHelper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpCandidates;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpRouter;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;

/**
 * 查询丰富节点，用于根据evidence信息把业务翻译。查询改写，扩展。 此节点不需要提取关键词，如果混合检索，如es等库会自行分词并计算相关性。
 */
@Slf4j
@Component
@AllArgsConstructor
public class QueryEnhanceNode implements NodeAction {

	private final LlmService llmService;

	private final JsonParseUtil jsonParseUtil;

	private final DataAgentProperties properties;

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {

		// 获取用户输入
		String userInput = StateUtil.getStringValue(state, INPUT_KEY);
		log.debug("User input for query enhance: {}", userInput);

		String evidence = StateUtil.getStringValue(state, EVIDENCE);
		String multiTurn = StateUtil.getStringValue(state, MULTI_TURN_CONTEXT, "(无)");
		List<Map<String, Object>> candidates = candidates(state);
		boolean forced = StateUtil.getObjectValue(state, FOLLOW_UP_FORCED, Boolean.class, false);

		// 构建查询处理提示
		String prompt = PromptHelper.appendSteering(PromptHelper.buildQueryEnhancePrompt(multiTurn, userInput, evidence,
				FollowUpCandidates.format(candidates)), StateUtil.getSteeringTexts(state));
		log.debug("Built query enhance prompt as follows \n {} \n", prompt);

		// 调用LLM进行查询处理
		Flux<ChatResponse> responseFlux = llmService.callUser(prompt);

		Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGenerator(this.getClass(), state,
				responseFlux,
				Flux.just(ChatResponseUtil.createResponse("正在进行问题增强..."),
						ChatResponseUtil.createPureResponse(TextType.JSON.getStartSign())),
				Flux.just(ChatResponseUtil.createPureResponse(TextType.JSON.getEndSign()),
						ChatResponseUtil.createResponse("\n问题增强完成！")),
				output -> handleQueryEnhance(output, candidates, forced));

		return Map.of(QUERY_ENHANCE_NODE_OUTPUT, generator);
	}

	private Map<String, Object> handleQueryEnhance(String llmOutput, List<Map<String, Object>> candidates,
			boolean forced) {
		// 获取处理结果
		String enhanceResult = MarkdownParserUtil.extractRawText(llmOutput.trim());
		log.debug("Query enhance result: {}", enhanceResult);

		// 解析处理结果，转成 QueryProcessOutputDTO
		QueryEnhanceOutputDTO queryEnhanceOutputDTO = null;
		try {
			queryEnhanceOutputDTO = jsonParseUtil.tryConvertToObject(enhanceResult, QueryEnhanceOutputDTO.class);
			log.debug("Successfully parsed query enhance result: {}", queryEnhanceOutputDTO);
		}
		catch (Exception e) {
			log.error("Failed to parse query enhance result", e);
		}

		if (queryEnhanceOutputDTO == null)
			return Map.of();
		// 路线由代码规则决定（spec 6.4）；没有候选、也不是 forceNew 时不记录路线
		FollowUpDecision decision = FollowUpRouter.decide(queryEnhanceOutputDTO.getFollowUp(), candidates, forced,
				properties.getFollowUp().isReuseEnabled());
		if (decision != null) {
			log.info("Follow-up route: rule={}, type={}, basedOnTurn={}, executed={}", decision.getRule(),
					decision.getType(), decision.getBasedOnTurn(), decision.getExecuted());
			return Map.of(QUERY_ENHANCE_NODE_OUTPUT, queryEnhanceOutputDTO, FOLLOW_UP_DECISION, decision);
		}
		// 返回处理结果
		return Map.of(QUERY_ENHANCE_NODE_OUTPUT, queryEnhanceOutputDTO);
	}

	@SuppressWarnings("unchecked")
	private static List<Map<String, Object>> candidates(OverAllState state) {
		Object value = state.value(FOLLOW_UP_CANDIDATES).orElse(null);
		return value instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
	}

}
