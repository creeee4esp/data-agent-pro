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
import static org.mockito.ArgumentMatchers.anyString;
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
		when(turnMapper.selectById(anyString())).thenAnswer(invocation -> turns.stream()
			.filter(t -> t.getId().equals(invocation.getArgument(0)))
			.findFirst()
			.orElse(null));
		history = new TurnHistory(turnMapper, artifactMapper, properties);
		contextManager = new MultiTurnContextManager(properties, summaryService, history);
	}

	private TurnHistory history;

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

	/** 一轮完整的数据分析：理解、口径、选表和原因、思路、一步 SQL 和结果 */
	private void analysisTurn(int turnNo) {
		turn(turnNo, "Q" + turnNo);
		artifact(turnNo, "QUERY", 0, "{\"resolvedQuery\":\"R" + turnNo + "\",\"understanding\":\"U" + turnNo + "\"}");
		artifact(turnNo, "PLAN", 0, "{\"thoughtProcess\":\"T" + turnNo
				+ "\",\"steps\":[{\"step\":1,\"instruction\":\"不进卡片\"},{\"step\":2,\"instruction\":null}]}");
		artifact(turnNo, "SCHEMA", 0,
				"{\"tables\":[{\"name\":\"trade_order\",\"columns\":[\"id\",\"pay_amount\"]}],\"reason\":\"有支付金额\"}");
		artifact(turnNo, "SQL", 1, "{\"sql\":\"SELECT " + turnNo + "\\n  FROM trade_order\"}");
		artifact(turnNo, "RESULT", 1, "{\"columns\":[\"month\",\"sales\"],\"rowCount\":12,"
				+ "\"rows\":[[\"2025-01\",\"10\"],[\"2025-02\",null]]}");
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
	void formatsTheLatestTurnAsAFullCardWithResultRows() {
		analysisTurn(1);
		artifact(1, "STEERING", 0, "{\"items\":[{\"seq\":1,\"text\":\"扣掉退款\"},{\"seq\":2,\"text\":\"按月\"}]}");
		artifact(1, "RESULT", 2, "{\"columns\":[\"x\"],\"rowCount\":3}");
		artifact(1, "SQL", 2, "{\"sql\":\"SELECT 2\"}");

		assertEquals("""
				第 1 轮问：Q1（运行中补充：扣掉退款；按月）
				  理解：U1
				  口径：R1
				  选表：trade_order(id, pay_amount)
				  原因：有支付金额
				  思路：T1
				  第 1 步 SQL：SELECT 1 FROM trade_order
				  第 1 步结果：12 行（month, sales）：2025-01 10；2025-02 NULL；……
				  第 2 步 SQL：SELECT 2
				  第 2 步结果：3 行（x）""", contextManager.buildContext(SESSION));
	}

	@Test
	void chitChatTurn_hasQuestionAndReplyOnly() {
		turn(1, "你好");
		artifact(1, "ANSWER", 0, "{\"text\":\"你好，我可以帮你查询数据。\"}");

		assertEquals("第 1 轮问：你好\n  回复：你好，我可以帮你查询数据。", contextManager.buildContext(SESSION));
	}

	@Test
	void everyRawTurnCarriesSql_onlyTheLatestCarriesResultRows() {
		for (int i = 1; i <= 3; i++) {
			analysisTurn(i);
		}

		String context = contextManager.buildContext(SESSION);

		assertTrue(context.contains("SELECT 1 FROM trade_order"));
		assertTrue(context.contains("第 1 步结果：12 行（month, sales）\n第 2 轮问"));
		assertTrue(context.endsWith("第 1 步结果：12 行（month, sales）：2025-01 10；2025-02 NULL；……"));
	}

	@Test
	void reusedTurn_pointsToItsBaseTurnInsteadOfRepeatingTheTables() {
		analysisTurn(1);
		analysisTurn(2);
		turns.get(1).setParentTurnId("t1");
		turns.get(1).setFollowUpType("REFINE");
		artifact(2, "ROUTE", 0, "{\"rule\":\"R-REFINE\",\"executed\":\"REUSE\"}");

		String context = contextManager.buildContext(SESSION);

		assertTrue(context.contains("第 2 轮问：Q2（在第 1 轮基础上修改）\n  理解：U2\n  口径：R2\n  选表：同第 1 轮\n  思路：T2"));
	}

	@Test
	void extendTurn_keepsItsOwnTables() {
		analysisTurn(1);
		analysisTurn(2);
		turns.get(1).setParentTurnId("t1");
		turns.get(1).setFollowUpType("EXTEND");
		artifact(2, "ROUTE", 0, "{\"rule\":\"R-EXTEND\",\"executed\":\"FULL\"}");

		String context = contextManager.buildContext(SESSION);

		assertTrue(context.contains("第 2 轮问：Q2（在第 1 轮基础上补充数据）"));
		assertTrue(context.contains("第 2 轮问：Q2（在第 1 轮基础上补充数据）\n  理解：U2\n  口径：R2\n  选表：trade_order(id, pay_amount)"));
	}

	@Test
	void summaryCard_dropsSqlAndResultRows() {
		analysisTurn(1);

		String card = history.format(history.completedAfter(SESSION, 0).get(0), TurnHistory.Detail.SUMMARY);

		assertFalse(card.contains("SELECT"));
		assertTrue(card.endsWith("思路：T1\n  第 1 步结果：12 行（month, sales）"));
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

		assertEquals("第 1 轮问：旧问题\n  思路：旧计划", contextManager.buildContext(SESSION));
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
