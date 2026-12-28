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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FollowUpTurnsTest {

	private ChatTurnMapper turnMapper;

	private DataAgentProperties properties;

	private FollowUpTurns followUpTurns;

	@BeforeEach
	void setUp() {
		turnMapper = mock(ChatTurnMapper.class);
		properties = new DataAgentProperties();
		followUpTurns = new FollowUpTurns(turnMapper, properties);
	}

	private static ChatTurnIndexRow row(int turnNo, int schemas, int sqls, LocalDateTime finishTime) {
		return new ChatTurnIndexRow("turn-" + turnNo, turnNo, finishTime, schemas, sqls);
	}

	@Test
	void build_marksEachTurnReusableOrNotWithTheReason() {
		LocalDateTime now = LocalDateTime.now();
		when(turnMapper.selectCompletedIndex("s1")).thenReturn(List.of(row(1, 1, 1, now.minusHours(30)),
				row(2, 0, 0, now), row(3, 1, 0, now), row(4, 1, 2, now.minusMinutes(5))));

		List<Map<String, Object>> turns = followUpTurns.build("s1", false);

		assertEquals(List.of(1, 2, 3, 4), turns.stream().map(t -> t.get("turnNo")).toList());
		assertEquals("那一轮完成得太早", turns.get(0).get("reason"));
		assertEquals("那一轮没有选表", turns.get(1).get("reason"));
		assertEquals("那一轮没有执行成功的 SQL", turns.get(2).get("reason"));
		assertEquals(true, turns.get(3).get("reusable"));
		assertEquals("turn-4", turns.get(3).get("turnId"));
		assertEquals(false, turns.get(0).get("reusable"));
	}

	@Test
	void build_forceNewOrDisabled_isEmptyWithoutQuerying() {
		assertTrue(followUpTurns.build("s1", true).isEmpty());
		properties.getFollowUp().setEnabled(false);
		assertTrue(followUpTurns.build("s1", false).isEmpty());

		verifyNoInteractions(turnMapper);
	}

	@Test
	void build_failure_isEmpty() {
		when(turnMapper.selectCompletedIndex("s1")).thenThrow(new IllegalStateException("db down"));

		assertTrue(followUpTurns.build("s1", false).isEmpty());
	}

}
