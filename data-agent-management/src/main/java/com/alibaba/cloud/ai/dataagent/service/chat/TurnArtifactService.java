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

import com.alibaba.cloud.ai.dataagent.entity.ChatTurnArtifact;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnArtifactMapper;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 轮次产物的写入和读取。写入失败只记日志，不影响本次回答（spec 5.3）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TurnArtifactService {

	/** 当前所有产物的 payload 结构版本 */
	static final int PAYLOAD_VERSION = 1;

	private final ChatTurnArtifactMapper mapper;

	/**
	 * 覆盖写入一个产物：先 update，没有这一行再 insert；insert 撞上并发写入的同一行时再 update 一次。
	 * @param stepNo 计划步骤号，整轮级别的产物传 0
	 * @param payload 会被序列化成 JSON
	 */
	public void save(String turnId, ArtifactKind kind, int stepNo, Object payload) {
		if (turnId == null || payload == null) {
			return;
		}
		try {
			ChatTurnArtifact artifact = ChatTurnArtifact.builder()
				.turnId(turnId)
				.kind(kind.name())
				.stepNo(stepNo)
				.payloadVersion(PAYLOAD_VERSION)
				.payload(JsonUtil.getObjectMapper().writeValueAsString(payload))
				.updateTime(LocalDateTime.now())
				.build();
			if (mapper.update(artifact) > 0) {
				return;
			}
			try {
				mapper.insert(artifact);
			}
			catch (DuplicateKeyException e) {
				mapper.update(artifact);
			}
		}
		catch (Exception e) {
			log.warn("Failed to save {} artifact (step {}) for turn {}", kind, stepNo, turnId, e);
		}
	}

	/** 清掉这一轮所有的步骤级产物。 */
	public void clearSteps(String turnId) {
		if (turnId == null) {
			return;
		}
		try {
			mapper.deleteSteps(turnId);
		}
		catch (Exception e) {
			log.warn("Failed to clear step artifacts for turn {}", turnId, e);
		}
	}

	/** 这一轮的全部产物，按步骤号、类型排序。T3 起用于生成多轮历史。 */
	public List<ChatTurnArtifact> list(String turnId) {
		return mapper.selectByTurn(turnId);
	}

}
