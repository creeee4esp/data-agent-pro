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

import com.alibaba.cloud.ai.dataagent.service.langfuse.ModelCallSource;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import io.opentelemetry.context.Context;

import com.alibaba.cloud.ai.dataagent.entity.ChatContextSummary;
import com.alibaba.cloud.ai.dataagent.mapper.ChatContextSummaryMapper;
import com.alibaba.cloud.ai.dataagent.prompt.PromptConstant;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

/**
 * 多轮上下文的异步摘要。
 * <ul>
 * <li>一轮结束后，摘要之后的原文超过 {@code maxRawTurns} 轮就异步做一次摘要：旧摘要 + 较早的若干轮 → 新摘要，最近
 * {@code keepRecentTurns} 轮保留原文；</li>
 * <li>同一会话同时只有一个摘要任务：本实例内用一个集合去重，跨实例用表上的租约；</li>
 * <li>幂等：写入时校验版本号和租约，对不上就丢弃结果；</li>
 * <li>失败不重试：释放租约、记日志，等下一轮结束时再触发。</li>
 * </ul>
 */
@Slf4j
@Service
public class ContextSummaryService {

	private final ChatContextSummaryMapper summaryMapper;

	private final ChatMemoryRepository chatMemoryRepository;

	private final LlmService llmService;

	private final ExecutorService executorService;

	private final DataAgentProperties properties;

	/**
	 * 本实例正在摘要的会话，避免同一实例重复提交任务
	 */
	private final Set<String> runningTasks = ConcurrentHashMap.newKeySet();

	public ContextSummaryService(ChatContextSummaryMapper summaryMapper, ChatMemoryRepository chatMemoryRepository,
			LlmService llmService, @Qualifier("dbOperationExecutor") ExecutorService executorService,
			DataAgentProperties properties) {
		this.summaryMapper = summaryMapper;
		this.chatMemoryRepository = chatMemoryRepository;
		this.llmService = llmService;
		this.executorService = executorService;
		this.properties = properties;
	}

	/**
	 * 当前已持久化的摘要；没有摘要或未开启时返回{@code null}
	 */
	public ChatContextSummary find(String conversationId) {
		if (!properties.getContextSummary().isEnabled()) {
			return null;
		}
		ChatContextSummary summary = summaryMapper.selectByConversationId(conversationId);
		return summary == null || !StringUtils.hasText(summary.getSummary()) ? null : summary;
	}

	/**
	 * 一轮结束后调用:摘要之后的原文超过上限时，提交一个异步摘要任务
	 * @param totalTurns 当前会话的总轮数（含刚结束的这一轮）
	 */
	public void scheduleIfNeeded(String conversationId, int totalTurns) {
		DataAgentProperties.ContextSummary config = properties.getContextSummary();
		if (!config.isEnabled() || !StringUtils.hasText(conversationId)) {
			return;
		}
		ChatContextSummary current = summaryMapper.selectByConversationId(conversationId);
		int covered = current == null ? 0 : current.getCoveredTurns();
		if (totalTurns - covered <= config.getMaxRawTurns()) {
			return;
		}
		if (!runningTasks.add(conversationId)) {
			return;
		}
		Context background = ModelCallSource.BACKGROUND_SUMMARY.backgroundContext();
		CompletableFuture.runAsync(background.wrap(() -> summarize(conversationId)), executorService)
			.whenComplete((unused, error) -> runningTasks.remove(conversationId));
	}

	/**
	 * 执行一次摘要。包级可见: 测试直接调用，不经过线程池
	 */
	void summarize(String conversationId) {
		DataAgentProperties.ContextSummary config = properties.getContextSummary();
		LocalDateTime now = LocalDateTime.now();
		ensureRow(conversationId, now);
		String token = UUID.randomUUID().toString();
		if (summaryMapper.claimLease(conversationId, token, now.plusSeconds(config.getLeaseSeconds()), now) == 0) {
			log.debug("Summary for conversation {} is already running elsewhere, skip", conversationId);
			return;
		}
		boolean written = false;
		try {
			// 抢到租约之后再读：拿到的版本号就是这次写入要校验的版本号
			ChatContextSummary current = summaryMapper.selectByConversationId(conversationId);
			List<ConversationTurn> turns = ConversationTurn
				.fromMessages(chatMemoryRepository.findByConversationId(conversationId));
			int covered = current.getCoveredTurns();
			int end = Math.min(covered + config.getMaxBatchTurns(), turns.size() - config.getKeepRecentTurns());
			if (end <= covered) {
				return;
			}
			String summary = requestSummary(current.getSummary(), covered, turns.subList(covered, end), end);
			if (!StringUtils.hasText(summary)) {
				log.warn("Empty summary for conversation {}, turns {}-{}", conversationId, covered + 1, end);
				return;
			}
			written = summaryMapper.updateSummary(conversationId, summary.trim(), end, current.getVersion(), token,
					LocalDateTime.now()) == 1;
			if (written) {
				log.info("Summarized conversation {}: covered turns {} -> {}", conversationId, covered, end);
			}
			else {
				log.warn("Summary for conversation {} discarded: version or lease changed", conversationId);
			}
		}
		catch (RuntimeException e) {
			log.warn("Summary for conversation {} failed: {}", conversationId, e.toString());
		}
		finally {
			if (!written) {
				summaryMapper.releaseLease(conversationId, token);
			}
		}
	}

	/**
	 * 第一次摘要时还没有这一行: 插入一行空摘要; 并发插入时主键冲突，忽略即可
	 */
	private void ensureRow(String conversationId, LocalDateTime now) {
		if (summaryMapper.selectByConversationId(conversationId) != null) {
			return;
		}
		try {
			summaryMapper.insertEmpty(conversationId, now);
		}
		catch (DuplicateKeyException e) {
			log.debug("Summary row for conversation {} created concurrently", conversationId);
		}
	}

	private String requestSummary(String oldSummary, int covered, List<ConversationTurn> turns, int end) {
		StringBuilder text = new StringBuilder();
		for (int i = 0; i < turns.size(); i++) {
			text.append("第 ").append(covered + i + 1).append(" 轮\n").append(turns.get(i).format()).append("\n\n");
		}
		Map<String, Object> params = new HashMap<>();
		params.put("old_summary", StringUtils.hasText(oldSummary) ? oldSummary : "无");
		params.put("covered_turns", covered);
		params.put("start_turn", covered + 1);
		params.put("end_turn", end);
		params.put("turns", text.toString().trim());
		String prompt = PromptConstant.getContextSummaryPromptTemplate().render(params);
		Context background = Context.current();
		return llmService.toStringFlux(llmService.callUser(prompt))
			.contextWrite(ctx -> ctx.put(NodeTracingLifecycleListener.REACTOR_CONTEXT_KEY, background))
			.collect(StringBuilder::new, StringBuilder::append)
			.map(StringBuilder::toString)
			.block(Duration.ofSeconds(properties.getContextSummary().getLlmTimeoutSeconds()));
	}

}
