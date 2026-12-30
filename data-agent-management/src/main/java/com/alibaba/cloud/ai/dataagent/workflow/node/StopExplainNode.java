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

import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.TableDTO;
import com.alibaba.cloud.ai.dataagent.prompt.PromptConstant;
import com.alibaba.cloud.ai.dataagent.prompt.PromptHelper;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;

/**
 * 走不下去时说明原因并结束这一轮（docs/specs/2026-12-30-turn-context-and-stop-explain-spec.md 第 4.3 节）。
 * <p>
 * 调一次模型，告诉用户为什么没能完成、下一步可以怎么做；能通过提问解决的就提一个具体的问题。回复写进 FINAL_ANSWER，由 TurnArtifactRecorder
 * 记为这一轮的"回复"。模型调用失败或没有输出时用固定模板，保证这一轮有回复。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StopExplainNode implements NodeAction {

	static final int MAX_NAMES = 10;

	private final LlmService llmService;

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		StopReasons.Resolved reason = StopReasons.resolve(state);
		log.info("Stopping run: node={}, reason={}, detail={}", reason.node(), reason.reason(), reason.detail());
		String fallback = fallbackAnswer(reason.reason());

		Flux<ChatResponse> answerFlux;
		try {
			String prompt = PromptHelper.appendSteering(buildPrompt(state, reason), StateUtil.getSteeringTexts(state));
			log.debug("Built stop-explain prompt as follows \n {} \n", prompt);
			answerFlux = llmService.callUser(prompt).onErrorResume(e -> {
				log.warn("Stop explanation failed, using the fallback answer", e);
				return Flux.empty();
			});
		}
		catch (RuntimeException e) {
			log.warn("Failed to build the stop explanation, using the fallback answer", e);
			answerFlux = Flux.empty();
		}

		Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGeneratorWithMessages(this.getClass(),
				state, "正在整理没能完成的原因...\n", null, text -> {
					Map<String, Object> result = new HashMap<>();
					result.put(FINAL_ANSWER, StringUtils.isBlank(text) ? fallback : text.strip());
					// 推断出的原因也写回状态，供轨迹标签和排查使用
					result.put(STOP_REASON, StopReasons.of(reason.node(), reason.reason(), reason.detail()));
					return result;
				}, answerFlux);
		return Map.of(FINAL_ANSWER, generator);
	}

	static String fallbackAnswer(String reason) {
		return "这次没能完成：" + StopReasons.label(reason) + "。可以换个说法，或者补充更具体的信息后再试。";
	}

	private static String buildPrompt(OverAllState state, StopReasons.Resolved reason) {
		QueryEnhanceOutputDTO query = StateUtil.getObjectValue(state, QUERY_ENHANCE_NODE_OUTPUT,
				QueryEnhanceOutputDTO.class, (QueryEnhanceOutputDTO) null);
		Map<String, Object> params = new HashMap<>();
		params.put("multi_turn", StateUtil.getStringValue(state, MULTI_TURN_CONTEXT, "(无)"));
		params.put("question", StateUtil.getStringValue(state, INPUT_KEY, ""));
		params.put("canonical_query",
				query == null || StringUtils.isBlank(query.getCanonicalQuery()) ? "(无)" : query.getCanonicalQuery());
		params.put("stage", StopReasons.stage(reason.node()));
		params.put("reason", StopReasons.label(reason.reason()));
		params.put("detail", StringUtils.defaultIfBlank(reason.detail(), "(无)"));
		params.put("knowledge", joinOrNone(knowledgeNames(state)));
		params.put("tables", joinOrNone(tableNames(state)));
		return PromptConstant.getStopExplainPromptTemplate().render(params);
	}

	/** 这一轮找到的知识名称，去重，最多 10 个 */
	static List<String> knowledgeNames(OverAllState state) {
		Set<String> names = new LinkedHashSet<>();
		Object items = state.value(EVIDENCE_ITEMS).orElse(null);
		if (items instanceof List<?> list) {
			for (Object item : list) {
				if (item instanceof Map<?, ?> map && map.get("name") != null
						&& StringUtils.isNotBlank(map.get("name").toString())) {
					names.add(map.get("name").toString().strip());
				}
			}
		}
		return new ArrayList<>(names).subList(0, Math.min(MAX_NAMES, names.size()));
	}

	private static List<String> tableNames(OverAllState state) {
		List<String> names = new ArrayList<>();
		try {
			SchemaDTO schema = StateUtil.getObjectValue(state, TABLE_RELATION_OUTPUT, SchemaDTO.class,
					(SchemaDTO) null);
			if (schema != null && schema.getTable() != null) {
				for (TableDTO table : schema.getTable()) {
					names.add(table.getName());
				}
			}
		}
		catch (RuntimeException e) {
			log.debug("No usable table selection in state", e);
		}
		return names;
	}

	private static String joinOrNone(List<String> names) {
		return names.isEmpty() ? "(无)" : String.join("；", names);
	}

}
