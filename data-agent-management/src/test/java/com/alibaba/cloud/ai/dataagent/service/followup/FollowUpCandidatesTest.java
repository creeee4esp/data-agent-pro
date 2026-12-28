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

import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FollowUpCandidatesTest {

	private TurnHistory turnHistory;

	private DataAgentProperties properties;

	private FollowUpCandidates candidates;

	@BeforeEach
	void setUp() {
		turnHistory = mock(TurnHistory.class);
		properties = new DataAgentProperties();
		candidates = new FollowUpCandidates(turnHistory, properties);
	}

	private static TurnHistory.Entry entry(boolean withFrame) throws Exception {
		Map<String, JsonNode> artifacts = new LinkedHashMap<>();
		artifacts.put("SCHEMA#0", JsonUtil.getObjectMapper()
			.readTree(
					"{\"dialect\":\"mysql\",\"tables\":[{\"name\":\"trade_order\",\"columns\":[\"order_id\",\"pay_amount\"]},"
							+ "{\"name\":\"pay_refund\",\"columns\":[\"refund_amount\"]}]}"));
		if (withFrame) {
			artifacts.put("FRAME#0", JsonUtil.getObjectMapper()
				.readTree("{\"resolvedQuery\":\"统计 2025 年各月销售额\",\"metrics\":[\"销售额\"],\"dimensions\":[\"月份\"],"
						+ "\"filters\":[],\"timeRange\":{\"from\":\"2025-01-01\",\"to\":\"2025-12-31\"},\"compareTo\":null}"));
		}
		ChatTurn turn = ChatTurn.builder().id("turn-1").turnNo(1).question("2025 年各月的销售额是多少？").build();
		return new TurnHistory.Entry(turn, artifacts);
	}

	@Test
	void build_turnsTurnsIntoCandidates_withRecentLimitAndAge() throws Exception {
		properties.getFollowUp().setCandidateTurns(3);
		properties.getFollowUp().setMaxAge(Duration.ofHours(2));
		when(turnHistory.recentReusable(eq("s1"), any(), eq(3))).thenReturn(List.of(entry(true)));

		List<Map<String, Object>> result = candidates.build("s1", false);

		assertEquals(1, result.size());
		Map<String, Object> candidate = result.get(0);
		assertEquals(1, candidate.get("turnNo"));
		assertEquals("turn-1", candidate.get("turnId"));
		assertEquals("统计 2025 年各月销售额", candidate.get("resolvedQuery"));
		assertEquals(List.of(Map.of("name", "trade_order", "columns", List.of("order_id", "pay_amount")),
				Map.of("name", "pay_refund", "columns", List.of("refund_amount"))), candidate.get("tables"));
		verify(turnHistory).recentReusable(eq("s1"),
				org.mockito.ArgumentMatchers
					.argThat((LocalDateTime t) -> t.isBefore(LocalDateTime.now().minusMinutes(119))
							&& t.isAfter(LocalDateTime.now().minusMinutes(121))),
				eq(3));
	}

	@Test
	void build_forceNewOrDisabled_isEmptyWithoutQuerying() {
		assertTrue(candidates.build("s1", true).isEmpty());
		properties.getFollowUp().setEnabled(false);
		assertTrue(candidates.build("s1", false).isEmpty());

		verifyNoInteractions(turnHistory);
	}

	@Test
	void build_failure_isEmpty() {
		when(turnHistory.recentReusable(any(), any(), anyInt())).thenThrow(new IllegalStateException("db down"));

		assertTrue(candidates.build("s1", false).isEmpty());
	}

	@Test
	void format_showsQuestionFrameAndTables() throws Exception {
		when(turnHistory.recentReusable(any(), any(), anyInt())).thenReturn(List.of(entry(true)));

		String text = FollowUpCandidates.format(candidates.build("s1", false));

		assertEquals("""
				第 1 轮问：2025 年各月的销售额是多少？
				  口径：统计 2025 年各月销售额
				  框架：指标 销售额；维度 月份；时间 2025-01-01 至 2025-12-31
				  用表（只列出那一轮用到的列）：trade_order(order_id, pay_amount)；pay_refund(refund_amount)""", text);
	}

	@Test
	void format_withoutFrame_andEmpty() throws Exception {
		when(turnHistory.recentReusable(any(), any(), anyInt())).thenReturn(List.of(entry(false)));

		String text = FollowUpCandidates.format(candidates.build("s1", false));

		assertEquals("第 1 轮问：2025 年各月的销售额是多少？\n  用表（只列出那一轮用到的列）：trade_order(order_id, pay_amount)；pay_refund(refund_amount)",
				text);
		assertEquals("(无)", FollowUpCandidates.format(List.of()));
	}

}
