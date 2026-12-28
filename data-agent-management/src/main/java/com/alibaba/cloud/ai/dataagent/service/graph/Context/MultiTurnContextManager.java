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
package com.alibaba.cloud.ai.dataagent.service.graph.Context;

import com.alibaba.cloud.ai.dataagent.entity.ChatContextSummary;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 给模型的多轮上下文（spec 5.4）。从问答轮次和产物生成，不单独存储：摘要 + 摘要之后已完成轮次的原文。
 * <p>
 * 只有已完成的轮次会进入历史，正在运行的这一轮、失败或取消的轮次都不进入。
 */
@Component
@RequiredArgsConstructor
public class MultiTurnContextManager {

	static final String EMPTY = "(无)";

	private final DataAgentProperties properties;

	private final ContextSummaryService contextSummaryService;

	private final TurnHistory turnHistory;

	/**
	 * 组装多轮上下文：最新摘要 + 摘要之后的原文。
	 * <p>
	 * 原文最多取最近 {@code maxRawTurns} 轮，其中只有最近 {@code turn.context-sql-turns} 轮带
	 * SQL；摘要落后（失败或还没跑完）时， 中间没被摘要覆盖、也放不进原文的轮次省略，并注明省略了哪几轮。
	 * @param sessionId 会话 ID（conversationId）
	 */
	public String buildContext(String sessionId) {
		if (StringUtils.isBlank(sessionId)) {
			return EMPTY;
		}
		ChatContextSummary summary = contextSummaryService.find(sessionId);
		int covered = summary == null ? 0 : summary.getCoveredUntilTurnNo();
		List<TurnHistory.Entry> entries = turnHistory.completedAfter(sessionId, covered);
		int maxRaw = properties.getContextSummary().getMaxRawTurns();
		int from = Math.max(0, entries.size() - maxRaw);

		List<String> parts = new ArrayList<>();
		if (covered > 0) {
			parts.add("历史摘要（第 1～" + covered + " 轮）: " + summary.getSummary());
		}
		if (from > 0) {
			parts.add("（第 " + entries.get(0).turn().getTurnNo() + "～" + entries.get(from - 1).turn().getTurnNo()
					+ " 轮尚未纳入摘要，已省略）");
		}
		List<TurnHistory.Entry> raw = entries.subList(from, entries.size());
		int withSqlFrom = raw.size() - properties.getTurn().getContextSqlTurns();
		for (int i = 0; i < raw.size(); i++) {
			parts.add(turnHistory.format(raw.get(i), i >= withSqlFrom));
		}
		return parts.isEmpty() ? EMPTY : String.join("\n", parts);
	}

	/** 一轮正常结束：摘要之后的原文太多时，异步做一次摘要。 */
	public void finishTurn(String sessionId) {
		contextSummaryService.scheduleIfNeeded(sessionId);
	}

}
