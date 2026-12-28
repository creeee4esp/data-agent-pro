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
package com.alibaba.cloud.ai.dataagent.service.feedback;

import com.alibaba.cloud.ai.dataagent.entity.ChatFeedback;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.enums.TurnStatus;
import com.alibaba.cloud.ai.dataagent.mapper.ChatFeedbackMapper;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnMapper;
import com.alibaba.cloud.ai.dataagent.vo.FeedbackStatus;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 回答评分（rating spec 第 4 节）。评分挂在轮次上：只能给会话里最新的、已完成的一轮打分，可以改分。
 * <p>
 * MySQL 是权威数据源：写库在事务里完成，提交后再交给一个单线程执行器同步到 Langfuse，按提交顺序串行，失败只记日志。 评分不是轮次产物，不进多轮上下文。
 */
@Slf4j
@Service
public class FeedbackService {

	private final ChatTurnMapper turnMapper;

	private final ChatFeedbackMapper feedbackMapper;

	private final LangfuseScoreClient scoreClient;

	private final TransactionOperations transactions;

	private final ExecutorService syncExecutor;

	@Autowired
	public FeedbackService(ChatTurnMapper turnMapper, ChatFeedbackMapper feedbackMapper,
			LangfuseScoreClient scoreClient, TransactionOperations transactions) {
		this(turnMapper, feedbackMapper, scoreClient, transactions, Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "feedback-langfuse-sync");
			thread.setDaemon(true);
			return thread;
		}));
	}

	/** 测试用：可以传入同步执行的执行器 */
	FeedbackService(ChatTurnMapper turnMapper, ChatFeedbackMapper feedbackMapper, LangfuseScoreClient scoreClient,
			TransactionOperations transactions, ExecutorService syncExecutor) {
		this.turnMapper = turnMapper;
		this.feedbackMapper = feedbackMapper;
		this.scoreClient = scoreClient;
		this.transactions = transactions;
		this.syncExecutor = syncExecutor;
	}

	/**
	 * 打分或改分。
	 * @throws ResponseStatusException 400：score 不是 1～5；404：轮次不属于会话；409：不是最新一轮或者还没完成
	 */
	public FeedbackStatus rate(String sessionId, String turnId, Integer score) {
		if (score == null || score < 1 || score > 5) {
			throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "score must be an integer from 1 to 5");
		}
		transactions.executeWithoutResult(status -> save(sessionId, turnId, score));
		// 提交之后再同步：同步失败不影响已经保存的评分
		syncExecutor.execute(() -> sync(turnId));
		return new FeedbackStatus(turnId, true, score);
	}

	private void save(String sessionId, String turnId, int score) {
		// 和创建轮次同一把锁：新问题刚发出时，旧的一轮不能抢先改分
		turnMapper.lockSession(sessionId);
		ChatTurn turn = turnMapper.selectById(turnId);
		if (turn == null || !turn.getSessionId().equals(sessionId)) {
			throw new ResponseStatusException(HttpStatus.NOT_FOUND, "turn not found in this session");
		}
		// 先取最新一轮再看状态：新问题正在运行或已失败时，旧的一轮不能重新变得能打分
		ChatTurn latest = turnMapper.selectLatestBySession(sessionId);
		if (latest == null || !latest.getId().equals(turnId) || !isRatable(latest)) {
			throw new ResponseStatusException(HttpStatus.CONFLICT, "only the latest completed turn can be rated");
		}
		ChatFeedback feedback = ChatFeedback.builder()
			.turnId(turnId)
			.traceId(StringUtils.hasText(turn.getTraceId()) ? turn.getTraceId() : null)
			.score(score)
			.updateTime(LocalDateTime.now())
			.build();
		if (feedbackMapper.update(feedback) > 0) {
			return;
		}
		try {
			feedbackMapper.insert(feedback);
		}
		catch (DuplicateKeyException e) {
			feedbackMapper.update(feedback);
		}
	}

	/** 会话里最新一轮的评分状态，刷新页面、切回会话时用 */
	public FeedbackStatus latest(String sessionId) {
		ChatTurn latest = turnMapper.selectLatestBySession(sessionId);
		if (latest == null) {
			return new FeedbackStatus(null, false, null);
		}
		if (!isRatable(latest)) {
			return new FeedbackStatus(latest.getId(), false, null);
		}
		ChatFeedback feedback = feedbackMapper.selectByTurn(latest.getId());
		return new FeedbackStatus(latest.getId(), true, feedback == null ? null : feedback.getScore());
	}

	/** 把这一轮当前的评分写到 Langfuse；执行时重新读库，拿到的是最新的分和版本 */
	void sync(String turnId) {
		try {
			if (!scoreClient.isEnabled()) {
				return;
			}
			ChatFeedback feedback = feedbackMapper.selectByTurn(turnId);
			if (feedback == null || !StringUtils.hasText(feedback.getTraceId())) {
				return;
			}
			if (scoreClient.send(scoreId(turnId), feedback.getTraceId(), feedback.getScore())) {
				feedbackMapper.markSynced(turnId, feedback.getVersion());
			}
		}
		catch (Exception e) {
			log.warn("Failed to sync the rating of turn {} to Langfuse", turnId, e);
		}
	}

	/** 按轮次固定的 score id：改分时覆盖 Langfuse 里同一条 */
	static String scoreId(String turnId) {
		return LangfuseScoreClient.SCORE_NAME + "-" + turnId;
	}

	private static boolean isRatable(ChatTurn turn) {
		return TurnStatus.COMPLETED.name().equals(turn.getStatus());
	}

	@PreDestroy
	void shutdown() {
		syncExecutor.shutdown();
	}

}
