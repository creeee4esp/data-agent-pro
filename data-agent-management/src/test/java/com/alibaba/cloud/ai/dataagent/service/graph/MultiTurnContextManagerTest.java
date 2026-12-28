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
package com.alibaba.cloud.ai.dataagent.service.graph;

import com.alibaba.cloud.ai.dataagent.entity.ChatContextSummary;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurnArtifact;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnArtifactMapper;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.ContextSummaryService;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.MultiTurnContextManager;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link MultiTurnContextManager} 和 {@link TurnHistory}：多轮历史从已完成的轮次和产物生成（spec 5.4）。
 */
class MultiTurnContextManagerTest {

	private static final String SESSION = "s1";

	private final List<ChatTurn> turns = new ArrayList<>();

	private final List<ChatTurnArtifact> artifacts = new ArrayList<>();

	private DataAgentProperties properties;

	private ContextSummaryService summaryService;

	private MultiTurnContextManager contextManager;

	@BeforeEach
	void setUp() {
		properties = new DataAgentProperties();
		summaryService = mock(ContextSummaryService.class);
		ChatTurnMapper turnMapper = mock(ChatTurnMapper.class);
		ChatTurnArtifactMapper artifactMapper = mock(ChatTurnArtifactMapper.class);
		when(turnMapper.selectCompletedAfter(eq(SESSION), anyInt())).thenAnswer(invocation -> {
			int after = invocation.getArgument(1);
			return turns.stream().filter(t -> t.getTurnNo() > after).toList();
		});
		when(artifactMapper.selectByTurnIds(anyList())).thenAnswer(invocation -> {
			List<String> ids = invocation.getArgument(0);
			return artifacts.stream().filter(a -> ids.contains(a.getTurnId())).toList();
		});
		contextManager = new MultiTurnContextManager(properties, summaryService,
				new TurnHistory(turnMapper, artifactMapper, properties));
	}

	private void turn(int turnNo, String question) {
		turns.add(ChatTurn.builder()
			.id("t" + turnNo)
			.sessionId(SESSION)
			.turnNo(turnNo)
			.question(question)
			.status("COMPLETED")
			.build());
	}

	private void artifact(int turnNo, String kind, int step, String payload) {
		artifacts.add(ChatTurnArtifact.builder()
			.turnId("t" + turnNo)
			.kind(kind)
			.stepNo(step)
			.payloadVersion(1)
			.payload(payload)
			.build());
	}

	/** 一轮完整的数据分析：计划、用表、一步 SQL 和结果 */
	private void analysisTurn(int turnNo) {
		turn(turnNo, "Q" + turnNo);
		artifact(turnNo, "PLAN", 0, "{\"steps\":[{\"step\":1,\"instruction\":\"P" + turnNo + "\"}]}");
		artifact(turnNo, "SCHEMA", 0, "{\"tables\":[{\"name\":\"trade_order\",\"columns\":[\"id\"]}]}");
		artifact(turnNo, "SQL", 1, "{\"sql\":\"SELECT " + turnNo + "\"}");
		artifact(turnNo, "RESULT", 1, "{\"columns\":[\"month\",\"sales\"],\"rowCount\":12}");
	}

	private static ChatContextSummary summary(String text, int coveredUntilTurnNo) {
		ChatContextSummary summary = new ChatContextSummary();
		summary.setConversationId(SESSION);
		summary.setSummary(text);
		summary.setCoveredUntilTurnNo(coveredUntilTurnNo);
		return summary;
	}

	@Test
	void noCompletedTurns_returnsPlaceholder() {
		assertEquals("(无)", contextManager.buildContext(SESSION));
		assertEquals("(无)", contextManager.buildContext(" "));
	}

	@Test
	void formatsTheWholeTurn() {
		analysisTurn(1);
		artifact(1, "STEERING", 0, "{\"items\":[{\"seq\":1,\"text\":\"扣掉退款\"},{\"seq\":2,\"text\":\"按月\"}]}");
		artifact(1, "FRAME", 0, "{\"resolvedQuery\":\"统计 2025 年各月销售额（扣除退款）\"}");
		artifact(1, "RESULT", 2, "{\"columns\":[\"x\"],\"rowCount\":3}");
		artifact(1, "SQL", 2, "{\"sql\":\"SELECT 2\"}");

		assertEquals("""
				第 1 轮问：Q1（运行中补充：扣掉退款；按月）
				  口径：统计 2025 年各月销售额（扣除退款）
				  计划：P1
				  用表：trade_order
				  第 1 步 SQL：SELECT 1
				  第 1 步结果：12 行，列 month、sales
				  第 2 步 SQL：SELECT 2
				  第 2 步结果：3 行，列 x""", contextManager.buildContext(SESSION));
	}

	@Test
	void chitChatTurn_hasQuestionAndReplyOnly() {
		turn(1, "你好");
		artifact(1, "ANSWER", 0, "{\"text\":\"你好，我可以帮你查询数据。\"}");

		assertEquals("第 1 轮问：你好\n  回复：你好，我可以帮你查询数据。", contextManager.buildContext(SESSION));
	}

	@Test
	void onlyTheMostRecentTurnsCarrySql() {
		for (int i = 1; i <= 5; i++) {
			analysisTurn(i);
		}

		String context = contextManager.buildContext(SESSION);

		assertFalse(context.contains("SELECT 1"));
		assertFalse(context.contains("SELECT 2"));
		assertTrue(context.contains("SELECT 3"));
		assertTrue(context.contains("SELECT 5"));
		// 没带 SQL 的轮次仍然有结果形状
		assertTrue(context.contains("第 1 轮问：Q1\n  计划：P1\n  用表：trade_order\n  第 1 步结果：12 行"));
	}

	@Test
	void summaryCoversEarlierTurns_rawTextStartsAfterIt() {
		for (int i = 1; i <= 5; i++) {
			analysisTurn(i);
		}
		when(summaryService.find(SESSION)).thenReturn(summary("用户在看 2025 年销售额", 3));

		String context = contextManager.buildContext(SESSION);

		assertTrue(context.startsWith("历史摘要（第 1～3 轮）: 用户在看 2025 年销售额\n第 4 轮问：Q4"));
		assertFalse(context.contains("第 3 轮问"));
	}

	@Test
	void turnsBeyondTheRawLimit_areOmittedWithANote() {
		properties.getContextSummary().setMaxRawTurns(2);
		for (int i = 1; i <= 4; i++) {
			analysisTurn(i);
		}

		String context = contextManager.buildContext(SESSION);

		assertTrue(context.startsWith("（第 1～2 轮尚未纳入摘要，已省略）\n第 3 轮问：Q3"));
		assertTrue(context.contains("第 4 轮问：Q4"));
	}

	@Test
	void turnNumbersComeFromTheTurnTable() {
		// 第 2 轮被取消，不在已完成轮次里；历史里的编号和页面上的轮次一致
		analysisTurn(1);
		analysisTurn(3);

		String context = contextManager.buildContext(SESSION);

		assertTrue(context.contains("第 1 轮问：Q1"));
		assertTrue(context.contains("第 3 轮问：Q3"));
		assertFalse(context.contains("第 2 轮"));
	}

	@Test
	void legacyTurn_showsItsPlanText() {
		turn(1, "旧问题");
		artifact(1, "PLAN", 0, "{\"legacyText\":\"旧计划\"}");

		assertEquals("第 1 轮问：旧问题\n  计划：旧计划", contextManager.buildContext(SESSION));
	}

	@Test
	void unreadableArtifact_isSkipped() {
		turn(1, "Q1");
		artifact(1, "PLAN", 0, "not json");

		assertEquals("第 1 轮问：Q1", contextManager.buildContext(SESSION));
	}

	@Test
	void finishTurn_schedulesSummary() {
		contextManager.finishTurn(SESSION);

		verify(summaryService).scheduleIfNeeded(SESSION);
	}

}
