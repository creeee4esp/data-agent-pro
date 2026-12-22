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
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Manages multi-turn dialogue context for each thread. The context keeps a lightweight
 * history of user questions and the corresponding planner outputs so downstream prompts
 * can reference prior turns.
 */
@Slf4j
@Component
@AllArgsConstructor
public class MultiTurnContextManager {

	private final DataAgentProperties properties;

	private final ContextSummaryService contextSummaryService;

	private final ChatMemoryRepository chatMemoryRepository;

	private final Map<String, PendingTurn> pendingTurns = new ConcurrentHashMap<>();

	/**
	 * Start tracking a new turn for the given thread.
	 * @param threadId conversation thread id
	 * @param userQuestion latest user question
	 */
	public void beginTurn(String threadId, String userQuestion) {
		if (StringUtils.isAnyBlank(threadId, userQuestion)) {
			return;
		}
		pendingTurns.put(threadId, new PendingTurn(userQuestion.trim()));
	}

	/**
	 * Append planner output chunk for the current turn.
	 * @param threadId conversation thread id
	 * @param chunk planner streaming chunk
	 */
	public void appendPlannerChunk(String threadId, String chunk) {
		if (StringUtils.isAnyBlank(threadId, chunk)) {
			return;
		}
		PendingTurn pending = pendingTurns.get(threadId);
		if (pending != null) {
			pending.planBuilder.append(chunk);
		}
	}

	/**
	 * 记下用户在这一轮运行中暂停后补充的提示；本轮结束写入历史时附在问题后面，下一轮对话能看到用户纠正过什么。
	 * @param threadId conversation thread id
	 * @param steering 提示文本
	 */
	public void addSteering(String threadId, String steering) {
		if (StringUtils.isAnyBlank(threadId, steering)) {
			return;
		}
		PendingTurn pending = pendingTurns.get(threadId);
		if (pending != null) {
			pending.steering.add(steering.trim());
		}
	}

	/**
	 * 丢掉本轮已经收到的计划输出。Planner 被暂停打断时调用：恢复后 Planner 会从头重跑，半截计划不能留在历史里。
	 * @param threadId conversation thread id
	 */
	public void resetPlannerOutput(String threadId) {
		if (StringUtils.isBlank(threadId)) {
			return;
		}
		PendingTurn pending = pendingTurns.get(threadId);
		if (pending != null) {
			pending.planBuilder.setLength(0);
		}
	}

	/**
	 * Finalize current turn and add to history if planner output is available.
	 * @param threadId conversation thread id
	 */
	public void finishTurn(String threadId) {
		PendingTurn pending = pendingTurns.remove(threadId);
		if (pending == null) {
			return;
		}
		String plan = StringUtils.trimToEmpty(pending.planBuilder.toString());
		if (StringUtils.isBlank(plan)) {
			log.debug("No planner output recorded for thread {}, skipping history update", threadId);
			return;
		}

		String trimmedPlan = StringUtils.abbreviate(plan, properties.getMaxplanlength());
		// 保留完整历史，不再按固定窗口裁剪；超出部分由异步摘要压缩
		List<Message> messages = new ArrayList<>(chatMemoryRepository.findByConversationId(threadId));
		messages.add(new UserMessage(pending.questionWithSteering()));
		messages.add(new AssistantMessage(trimmedPlan));
		chatMemoryRepository.saveAll(threadId, messages);
		contextSummaryService.scheduleIfNeeded(threadId, ConversationTurn.fromMessages(messages).size());

	}

	/**
	 * Remove any pending turn data without touching persisted history. Typically used
	 * when a run is aborted.
	 * @param threadId conversation thread id
	 */
	public void discardPending(String threadId) {
		pendingTurns.remove(threadId);
	}

	/**
	 * Restart the latest turn so a new planner output can replace it (e.g. after human
	 * feedback). The last stored turn will be removed and its question reused.
	 * @param threadId conversation thread id
	 */
	public void restartLastTurn(String threadId) {
		List<Message> messages = new ArrayList<>(chatMemoryRepository.findByConversationId(threadId));
		int lastUserIndex = -1;
		for (int i = messages.size() - 1; i >= 0; i--) {
			if (messages.get(i).getMessageType() == MessageType.USER) {
				lastUserIndex = i;
				break;
			}
		}
		if (lastUserIndex < 0) {
			return;
		}

		Message lastUserMessage = messages.get(lastUserIndex);
		chatMemoryRepository.saveAll(threadId, messages.subList(0, lastUserIndex));
		pendingTurns.put(threadId, new PendingTurn(lastUserMessage.getText()));
	}

	/**
	 * 组装多轮上下文：最新摘要 + 摘要之后的原文。
	 * <p>
	 * 原文最多取最近 {@code maxRawTurns} 轮；摘要落后（失败或还没跑完）时，中间没被摘要覆盖、也放不进原文的轮次省略，并注明省略了哪几轮。
	 * @param threadId conversation thread id
	 * @return formatted history string
	 */
	public String buildContext(String threadId) {
		List<ConversationTurn> turns = ConversationTurn
			.fromMessages(chatMemoryRepository.findByConversationId(threadId));
		ChatContextSummary summary = contextSummaryService.find(threadId);
		int covered = summary == null ? 0 : Math.min(summary.getCoveredTurns(), turns.size());
		int from = Math.max(covered, turns.size() - properties.getContextSummary().getMaxRawTurns());

		List<String> parts = new ArrayList<>();
		if (covered > 0) {
			parts.add("历史摘要（第 1～" + covered + " 轮）: " + summary.getSummary());
		}
		if (from > covered) {
			parts.add("（第 " + (covered + 1) + "～" + from + " 轮尚未纳入摘要，已省略）");
		}
		for (ConversationTurn turn : turns.subList(from, turns.size())) {
			parts.add(turn.format());
		}
		return parts.isEmpty() ? "(无)" : String.join("\n", parts);
	}

	private static class PendingTurn {

		private final String userQuestion;

		private final StringBuilder planBuilder = new StringBuilder();

		/** 运行中暂停后用户补充的提示，按时间先后 */
		private final List<String> steering = new ArrayList<>();

		private PendingTurn(String userQuestion) {
			this.userQuestion = userQuestion;
		}

		private String questionWithSteering() {
			if (steering.isEmpty()) {
				return userQuestion;
			}
			return userQuestion + "\n（运行中补充：" + String.join("；", steering) + "）";
		}

	}

}
