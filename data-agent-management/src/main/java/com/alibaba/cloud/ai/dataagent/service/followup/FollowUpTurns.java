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
package com.alibaba.cloud.ai.dataagent.service.followup;

import com.alibaba.cloud.ai.dataagent.entity.ChatTurnIndexRow;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 轮次索引（spec 6.2）：会话里所有已完成的轮次，以及每一轮能不能被追问复用。在新问题开始时组装，写进状态 FOLLOW_UP_TURNS，只给
 * {@link FollowUpRouter} 用，不进 prompt：模型只看多轮历史。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FollowUpTurns {

	private final ChatTurnMapper turnMapper;

	private final DataAgentProperties properties;

	/**
	 * @return 每项 {turnNo, turnId, reusable, reason}，按轮次号排序；关闭、forceNew 或出错时为空
	 */
	public List<Map<String, Object>> build(String sessionId, boolean forceNew) {
		DataAgentProperties.FollowUp config = properties.getFollowUp();
		if (forceNew || !config.isEnabled() || StringUtils.isBlank(sessionId)) {
			return new ArrayList<>();
		}
		try {
			LocalDateTime oldest = LocalDateTime.now().minus(config.getMaxAge());
			List<Map<String, Object>> turns = new ArrayList<>();
			for (ChatTurnIndexRow row : turnMapper.selectCompletedIndex(sessionId)) {
				String reason = notReusableReason(row, oldest);
				Map<String, Object> turn = new LinkedHashMap<>();
				turn.put("turnNo", row.getTurnNo());
				turn.put("turnId", row.getId());
				turn.put("reusable", reason == null);
				turn.put("reason", reason);
				// 有执行成功的 SQL 就有保存的结果行，只问结果时可以直接用
				turn.put("hasResult", row.getSqlCount() != null && row.getSqlCount() > 0);
				turns.add(turn);
			}
			return turns;
		}
		catch (RuntimeException e) {
			// 索引只影响是否复用，取不到就按新问题处理
			log.warn("Failed to build the turn index for session {}", sessionId, e);
			return new ArrayList<>();
		}
	}

	private static String notReusableReason(ChatTurnIndexRow row, LocalDateTime oldest) {
		if (row.getSchemaCount() == null || row.getSchemaCount() == 0) {
			return "那一轮没有选表";
		}
		if (row.getSqlCount() == null || row.getSqlCount() == 0) {
			return "那一轮没有执行成功的 SQL";
		}
		if (row.getFinishTime() == null || row.getFinishTime().isBefore(oldest)) {
			return "那一轮完成得太早";
		}
		return null;
	}

}
