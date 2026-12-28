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
package com.alibaba.cloud.ai.dataagent.service.graph.Context;

import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.enums.TurnStatus;
import com.alibaba.cloud.ai.dataagent.mapper.ChatSessionMapper;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnMapper;
import com.alibaba.cloud.ai.dataagent.service.chat.TurnArtifactService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.memory.ChatMemoryRepository;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 启动时把旧的 Spring AI 聊天记忆迁移成问答轮次（spec 5.7）：每对（用户问题，AI 计划）成为一个已完成的轮次，计划存成 PLAN 产物
 * {"legacyText"}。
 * <p>
 * 可以重复执行：只迁移在 chat_session 里存在、并且还没有任何轮次的会话。轮次号从 1 开始按旧记忆的顺序编，所以 chat_context_summary
 * 里旧的"覆盖了几轮"可以直接当作轮次号沿用。迁移后不再读写旧记忆。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LegacyChatMemoryMigrator {

	private final ChatMemoryRepository chatMemoryRepository;

	private final ChatSessionMapper sessionMapper;

	private final ChatTurnMapper turnMapper;

	private final TurnArtifactService artifactService;

	@EventListener(ApplicationReadyEvent.class)
	public void migrateAll() {
		List<String> conversationIds;
		try {
			conversationIds = chatMemoryRepository.findConversationIds();
		}
		catch (RuntimeException e) {
			log.warn("Unable to list legacy chat memory; skip migration", e);
			return;
		}
		int sessions = 0;
		int turns = 0;
		for (String conversationId : conversationIds) {
			try {
				int migrated = migrate(conversationId);
				if (migrated > 0) {
					sessions++;
					turns += migrated;
				}
			}
			catch (RuntimeException e) {
				// 并发迁移（多实例同时启动）会撞上 (session_id, turn_no) 唯一约束，由先到的那个完成
				log.warn("Failed to migrate legacy chat memory of conversation {}", conversationId, e);
			}
		}
		if (sessions > 0) {
			log.info("Migrated legacy chat memory: {} conversations, {} turns", sessions, turns);
		}
	}

	/**
	 * @return 迁移的轮数；不需要迁移时为 0
	 */
	int migrate(String conversationId) {
		if (sessionMapper.selectBySessionId(conversationId) == null || turnMapper.maxTurnNo(conversationId) > 0) {
			return 0;
		}
		List<ConversationTurn> legacy = ConversationTurn
			.fromMessages(chatMemoryRepository.findByConversationId(conversationId));
		LocalDateTime now = LocalDateTime.now();
		for (int i = 0; i < legacy.size(); i++) {
			ChatTurn turn = ChatTurn.builder()
				.id(UUID.randomUUID().toString())
				.sessionId(conversationId)
				.turnNo(i + 1)
				.question(legacy.get(i).getQuestion())
				.status(TurnStatus.COMPLETED.name())
				.createTime(now)
				.finishTime(now)
				.build();
			turnMapper.insertFinished(turn);
			artifactService.save(turn.getId(), ArtifactKind.PLAN, 0, Map.of("legacyText", legacy.get(i).getPlan()));
		}
		return legacy.size();
	}

}
