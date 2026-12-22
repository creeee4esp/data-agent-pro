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
package com.alibaba.cloud.ai.dataagent.service.graph.rewind;

import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.prompt.PromptConstant;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmCallContext;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.INPUT_KEY;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.QUERY_ENHANCE_NODE_OUTPUT;

/**
 * 用户带着提示恢复暂停的运行时，让模型从已经跑过的步骤里选一个回退目标（docs/specs/2026-12-22-rewind-router-spec.md）。
 * <p>
 * 任何问题（超时、异常、输出无法解析、选了不在列表里的候选）都退回"当前步骤"，恢复本身不会因此失败。
 */
@Slf4j
@Component
public class RewindRouter {

	/** 模型调用的节点 id：可以写进 llm.thinking-disabled-nodes 关闭推理 */
	public static final String NODE_ID = "REWIND_ROUTER";

	private static final int MAX_PLAN_CHARS = 2000;

	private static final BeanOutputConverter<RewindDecision> CONVERTER = new BeanOutputConverter<>(
			RewindDecision.class);

	private final LlmService llmService;

	private final DataAgentProperties properties;

	public RewindRouter(LlmService llmService, DataAgentProperties properties) {
		this.llmService = llmService;
		this.properties = properties;
	}

	/**
	 * @param candidates {@link RewindPlanner#plan} 的结果，最后一个是当前步骤
	 * @param latestState 最新 checkpoint 的 state
	 * @param previousSteering 之前已有的提示
	 * @param newSteering 这次的提示
	 * @param parentSpan 模型调用挂在它下面（Langfuse），可空
	 */
	public RewindChoice decide(List<RewindCandidate> candidates, Map<String, Object> latestState,
			List<String> previousSteering, String newSteering, Span parentSpan) {
		RewindCandidate current = candidates.get(candidates.size() - 1);
		if (candidates.size() == 1) {
			return new RewindChoice(current, "");
		}
		try {
			String prompt = buildPrompt(candidates, latestState, previousSteering, newSteering);
			Context parent = parentSpan == null ? Context.current() : Context.current().with(parentSpan);
			Flux<ChatResponse> flux;
			try (Scope ignored = LlmCallContext.withNode(parent, NODE_ID).makeCurrent()) {
				flux = llmService.callUser(prompt, RewindDecision.class);
			}
			String output = flux.map(ChatResponseUtil::getText)
				.reduce(new StringBuilder(), StringBuilder::append)
				.map(StringBuilder::toString)
				.block(properties.getRunControl().getRouterTimeout());
			RewindDecision decision = CONVERTER.convert(StringUtils.defaultString(output));
			if (decision != null && decision.getTarget() != null) {
				String target = decision.getTarget().trim();
				for (RewindCandidate candidate : candidates) {
					if (candidate.getId().equalsIgnoreCase(target)) {
						log.info("Rewind router chose {} ({}): {}", candidate.getId(), candidate.getLabel(),
								decision.getReason());
						return new RewindChoice(candidate, StringUtils.defaultString(decision.getReason()).trim());
					}
				}
			}
			log.warn("Rewind router returned an unknown target: {}", output);
		}
		catch (Exception e) {
			log.warn("Rewind router failed ({}); resuming from the interrupted step", e.toString());
		}
		return new RewindChoice(current, RewindChoice.FALLBACK_REASON);
	}

	String buildPrompt(List<RewindCandidate> candidates, Map<String, Object> state, List<String> previousSteering,
			String newSteering) {
		StringBuilder lines = new StringBuilder();
		for (RewindCandidate candidate : candidates) {
			lines.append(candidate.getId())
				.append(" | ")
				.append(candidate.getLabel())
				.append(" | 职责：")
				.append(NodeNames.responsibility(candidate.getNodeId()))
				.append("\n");
		}
		Map<String, Object> params = new HashMap<>();
		params.put("question", text(state.get(INPUT_KEY)));
		params.put("canonical_query", canonicalQuery(state.get(QUERY_ENHANCE_NODE_OUTPUT)));
		params.put("plan", StringUtils.abbreviate(text(state.get(PLANNER_NODE_OUTPUT)), MAX_PLAN_CHARS));
		params.put("previous_steering",
				previousSteering == null || previousSteering.isEmpty() ? "（无）" : String.join("\n", previousSteering));
		params.put("new_steering", newSteering);
		params.put("candidates", lines.toString().trim());
		params.put("format", CONVERTER.getFormat());
		return PromptConstant.getRewindRouterPromptTemplate().render(params);
	}

	private static String text(Object value) {
		return value == null || StringUtils.isBlank(value.toString()) ? "（无）" : value.toString();
	}

	private static String canonicalQuery(Object value) {
		if (value instanceof QueryEnhanceOutputDTO) {
			return text(((QueryEnhanceOutputDTO) value).getCanonicalQuery());
		}
		if (value instanceof Map) {
			Map<?, ?> map = (Map<?, ?>) value;
			Object query = map.containsKey("canonical_query") ? map.get("canonical_query") : map.get("canonicalQuery");
			return text(query);
		}
		return "（无）";
	}

}
