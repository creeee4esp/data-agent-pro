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
package com.alibaba.cloud.ai.dataagent.workflow.node;

import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.NodeExecution;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;
import static com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.execute;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ResultAnswerNodeTest {

	private LlmService llm;

	private TurnHistory history;

	private ResultAnswerNode node;

	@BeforeEach
	void setUp() throws Exception {
		llm = mock(LlmService.class);
		history = mock(TurnHistory.class);
		node = new ResultAnswerNode(llm, history, new DataAgentProperties());
		when(history.find("t1")).thenReturn(new TurnHistory.Entry(ChatTurn.builder().turnNo(1).build(), Map.of("SQL#1",
				JsonUtil.getObjectMapper().readTree("{\"instruction\":\"按月统计 GMV\",\"sql\":\"SELECT …\"}"), "RESULT#1",
				JsonUtil.getObjectMapper()
					.readTree(
							"""
									{"columns":["stat_month","gmv"],"rowCount":30,"rows":[["2025-05","6123400"],["2025-06","5100000"]],"truncated":true}
									"""))));
	}

	private OverAllState state(FollowUpDecision decision) {
		OverAllState state = new OverAllState();
		for (String key : List.of(FOLLOW_UP_DECISION, FOLLOW_UP_TURNS, INPUT_KEY, MULTI_TURN_CONTEXT, FINAL_ANSWER)) {
			state.registerKeyAndStrategy(key, new ReplaceStrategy());
		}
		state.updateState(Map.of(FOLLOW_UP_DECISION, decision, INPUT_KEY, "最高的是哪个月", FOLLOW_UP_TURNS,
				List.of(Map.of("turnNo", 1, "turnId", "t1", "reusable", true, "hasResult", true))));
		return state;
	}

	private static FollowUpDecision decision() {
		FollowUpDecision decision = new FollowUpDecision();
		decision.setType("ABOUT_RESULT");
		decision.setBasedOnTurn(1);
		decision.setParentTurnId("t1");
		decision.setExecuted(FollowUpDecision.EXECUTED_RESULT);
		return decision;
	}

	@Test
	void answersFromTheSavedRows() throws Exception {
		when(llm.callUser(anyString())).thenReturn(Flux.just(ChatResponseUtil.createPureResponse("2025-05 最高")));

		NodeExecution execution = execute(node.apply(state(decision())), FINAL_ANSWER);

		assertEquals("2025-05 最高", execution.finalResult().get(FINAL_ANSWER));
		ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
		verify(llm).callUser(prompt.capture());
		assertTrue(prompt.getValue().contains("2025-05 | 6123400"));
		assertTrue(prompt.getValue().contains("共 30 行，只保存了前 2 行"));
	}

	@Test
	void savedRowsNotEnough_queriesAgainReusingTheTables() throws Exception {
		when(llm.callUser(anyString())).thenReturn(Flux.just(ChatResponseUtil.createPureResponse("NEED_REQUERY")));

		NodeExecution execution = execute(node.apply(state(decision())), FINAL_ANSWER);

		assertNull(execution.finalResult().get(FINAL_ANSWER));
		FollowUpDecision next = (FollowUpDecision) execution.finalResult().get(FOLLOW_UP_DECISION);
		assertEquals(FollowUpDecision.EXECUTED_REUSE, next.getExecuted());
		assertTrue(next.getFallback().contains("不够回答"));
	}

	@Test
	void noSavedRows_queriesAgainWithoutCallingTheModel() throws Exception {
		FollowUpDecision decision = decision();
		decision.setParentTurnId("missing");

		NodeExecution execution = execute(node.apply(state(decision)), FINAL_ANSWER);

		verify(llm, never()).callUser(anyString());
		assertEquals(FollowUpDecision.EXECUTED_REUSE,
				((FollowUpDecision) execution.finalResult().get(FOLLOW_UP_DECISION)).getExecuted());
	}

}
