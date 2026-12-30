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

import com.alibaba.cloud.ai.dataagent.entity.ChatMessage;
import com.alibaba.cloud.ai.dataagent.entity.ChatSession;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.enums.TurnStatus;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceMapper;
import com.alibaba.cloud.ai.dataagent.mapper.ChatMessageMapper;
import com.alibaba.cloud.ai.dataagent.mapper.ChatSessionMapper;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntSupplier;

/**
 * 问答轮次的创建和状态流转（spec 5.1）。状态一律用条件更新，过期的回调不会覆盖新状态。
 * <p>
 * 除了 {@link #startTurn} 以外，所有方法出错只记日志，不影响本次回答。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TurnService {

	/** 自动补建会话时，标题取问题的前多少个字 */
	private static final int AUTO_TITLE_CHARS = 50;

	private final ChatTurnMapper turnMapper;

	private final ChatSessionMapper sessionMapper;

	private final ChatMessageMapper messageMapper;

	private final TurnArtifactService artifactService;

	/** 查智能体启用的数据源，记到轮次上；没有注入（部分单元测试）时不记 */
	private AgentDatasourceMapper agentDatasourceMapper;

	@Autowired(required = false)
	public void setAgentDatasourceMapper(AgentDatasourceMapper agentDatasourceMapper) {
		this.agentDatasourceMapper = agentDatasourceMapper;
	}

	/** 这一轮开始时智能体启用的数据源；查不到时为空，不影响提问 */
	private Integer activeDatasource(String agentId) {
		if (agentDatasourceMapper == null || agentId == null || !agentId.matches("\\d+")) {
			return null;
		}
		try {
			return agentDatasourceMapper.selectActiveDatasourceIdByAgentId(Long.valueOf(agentId));
		}
		catch (RuntimeException e) {
			log.warn("Failed to look up the active datasource of agent {}", agentId, e);
			return null;
		}
	}

	/** 会话里还没结束的轮次，没有时返回 null。 */
	public ChatTurn findOpenTurn(String sessionId) {
		return turnMapper.selectOpenBySession(sessionId);
	}

	/** 轮次是否属于这个会话，保存消息时用来校验前端传来的 turnId。 */
	public boolean belongsTo(String turnId, String sessionId) {
		ChatTurn turn = turnMapper.selectById(turnId);
		return turn != null && turn.getSessionId().equals(sessionId);
	}

	/**
	 * 新问题：在一个事务里锁会话、取消上一个没结束的轮次、创建新轮次、写入用户消息。
	 * 调用前，调用方要先释放上一个没结束轮次的运行资源（暂停记录、checkpoint、正在跑的流）。
	 */
	@Transactional
	public ChatTurn startTurn(String sessionId, String agentId, String question, String threadId) {
		LocalDateTime now = LocalDateTime.now();
		ensureSession(sessionId, agentId, question, now);
		turnMapper.lockSession(sessionId);
		turnMapper.cancelOpenBySession(sessionId, now);
		ChatTurn turn = ChatTurn.builder()
			.id(UUID.randomUUID().toString())
			.sessionId(sessionId)
			.turnNo(turnMapper.maxTurnNo(sessionId) + 1)
			.question(question)
			.status(TurnStatus.RUNNING.name())
			.threadId(threadId)
			.datasourceId(activeDatasource(agentId))
			.createTime(now)
			.build();
		turnMapper.insert(turn);
		messageMapper.insert(ChatMessage.builder()
			.sessionId(sessionId)
			.turnId(turn.getId())
			.role("user")
			.content(question)
			.messageType("text")
			.build());
		return turn;
	}

	public void paused(String threadId) {
		transition(threadId, TurnStatus.RUNNING, TurnStatus.PAUSED, threadId);
	}

	/** 从暂停恢复。回退分叉时 newThreadId 是新的图执行 ID；不回退时和 oldThreadId 相同。 */
	public void resumed(String oldThreadId, String newThreadId) {
		transition(oldThreadId, TurnStatus.PAUSED, TurnStatus.RUNNING, newThreadId);
	}

	public void waitingReview(String threadId) {
		transition(threadId, TurnStatus.RUNNING, TurnStatus.WAITING_REVIEW, threadId);
	}

	public void resumedFromReview(String threadId) {
		transition(threadId, TurnStatus.WAITING_REVIEW, TurnStatus.RUNNING, threadId);
	}

	public void completed(String threadId, String traceId) {
		update("complete", threadId, () -> turnMapper.complete(threadId, traceId, LocalDateTime.now()));
	}

	public void failed(String threadId) {
		finish(threadId, TurnStatus.FAILED);
	}

	public void cancelled(String threadId) {
		finish(threadId, TurnStatus.CANCELLED);
	}

	public void expired(String threadId) {
		finish(threadId, TurnStatus.EXPIRED);
	}

	/** 恢复时补充的提示：写成 STEERING 产物，内容是合并后的全部提示（覆盖写）。 */
	public void recordSteering(String turnId, List<Map<String, Object>> steering) {
		if (steering != null && !steering.isEmpty()) {
			artifactService.save(turnId, ArtifactKind.STEERING, 0, Map.of("items", steering));
		}
	}

	/** 追问路线：写入这一轮依据的轮次和类型（spec 6.4）。NEW 时 parentTurnId 为 null。 */
	public void recordFollowUp(String turnId, String parentTurnId, String followUpType) {
		try {
			turnMapper.updateFollowUp(turnId, parentTurnId, followUpType);
		}
		catch (RuntimeException e) {
			log.warn("Failed to record follow-up route of turn {}", turnId, e);
		}
	}

	/** 服务启动：运行中、暂停中的轮次已经无法恢复（暂停记录只在内存里），标为过期。 */
	@EventListener(ApplicationReadyEvent.class)
	public void expireInterruptedTurns() {
		try {
			int count = turnMapper.expireInterrupted(LocalDateTime.now());
			if (count > 0) {
				log.info("Marked {} interrupted turns as EXPIRED on startup", count);
			}
		}
		catch (RuntimeException e) {
			log.warn("Failed to expire interrupted turns on startup", e);
		}
	}

	private void ensureSession(String sessionId, String agentId, String question, LocalDateTime now) {
		if (sessionMapper.selectBySessionId(sessionId) != null) {
			sessionMapper.updateSessionTime(sessionId, now);
			return;
		}
		// 自己生成conversationId的API客户端：补全会话，保证每个轮次都有会话
		try {
			sessionMapper.insert(ChatSession.builder()
				.id(sessionId)
				.agentId(Integer.valueOf(agentId))
				.title(question.substring(0, Math.min(question.length(), AUTO_TITLE_CHARS)))
				.status("active")
				.createTime(now)
				.updateTime(now)
				.build());
		}
		catch (DuplicateKeyException e) {
			// 同一个会话的并发请求已经建好了
		}
	}

	private void transition(String threadId, TurnStatus from, TurnStatus to, String newThreadId) {
		update(from + "->" + to, threadId, () -> turnMapper.transition(threadId, from.name(), to.name(), newThreadId));
	}

	private void finish(String threadId, TurnStatus to) {
		update("finish as " + to, threadId,
				() -> turnMapper.finishOpenByThread(threadId, to.name(), LocalDateTime.now()));
	}

	private void update(String action, String threadId, IntSupplier sql) {
		if (threadId == null) {
			return;
		}
		try {
			if (sql.getAsInt() == 0) {
				// 没有匹配的轮次：非流式接口没有轮次，或者状态已经变了（过期的回调），都属正常
				log.debug("Turn update '{}' matched nothing for thread {}", action, threadId);
			}
		}
		catch (RuntimeException e) {
			log.warn("Turn update '{}' failed for thread {}", action, threadId, e);
		}
	}

}
