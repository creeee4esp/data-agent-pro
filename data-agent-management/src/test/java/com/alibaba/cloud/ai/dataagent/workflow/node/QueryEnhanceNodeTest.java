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
package com.alibaba.cloud.ai.dataagent.workflow.node;

import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.NodeExecution;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.dataagent.util.JsonParseUtil;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.EVIDENCE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.FOLLOW_UP_TURNS;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.FOLLOW_UP_DECISION;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.FOLLOW_UP_FORCED;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.INPUT_KEY;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.MULTI_TURN_CONTEXT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.QUERY_ENHANCE_NODE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.USER_STEERING;
import static com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.execute;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class QueryEnhanceNodeTest {

	@Mock
	private LlmService llmService;

	private QueryEnhanceNode queryEnhanceNode;

	private DataAgentProperties properties;

	@BeforeEach
	void setUp() {
		properties = new DataAgentProperties();
		queryEnhanceNode = new QueryEnhanceNode(llmService, new JsonParseUtil(llmService), properties);
	}

	private OverAllState createTestState() {
		OverAllState state = new OverAllState();
		state.registerKeyAndStrategy(INPUT_KEY, new ReplaceStrategy());
		state.registerKeyAndStrategy(EVIDENCE, new ReplaceStrategy());
		state.registerKeyAndStrategy(MULTI_TURN_CONTEXT, new ReplaceStrategy());
		state.registerKeyAndStrategy(QUERY_ENHANCE_NODE_OUTPUT, new ReplaceStrategy());
		return state;
	}

	@Test
	void apply_validQuery_returnsParsedQuery() throws Exception {
		OverAllState state = createTestState();
		state.updateState(Map.of(INPUT_KEY, "查询所有用户", EVIDENCE, "用户表包含id和name字段"));
		when(llmService.callUser(anyString())).thenReturn(Flux.just(ChatResponseUtil
			.createPureResponse("{\"canonical_query\":\"查询所有用户信息\",\"expanded_queries\":[\"查询用户\"]}")));

		NodeExecution execution = execute(queryEnhanceNode.apply(state), QUERY_ENHANCE_NODE_OUTPUT);
		QueryEnhanceOutputDTO output = output(execution);

		assertEquals("查询所有用户信息", output.getCanonicalQuery());
		assertEquals(List.of("查询用户"), output.getExpandedQueries());
		verify(llmService).callUser(anyString());
	}

	@Test
	void apply_withMultiTurnContext_includesContextInPrompt() throws Exception {
		OverAllState state = createTestState();
		state.updateState(Map.of(INPUT_KEY, "查询所有用户", EVIDENCE, "test evidence", MULTI_TURN_CONTEXT, "之前查询了订单表"));
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse("{\"canonical_query\":\"查询所有用户信息\"}")));

		NodeExecution execution = execute(queryEnhanceNode.apply(state), QUERY_ENHANCE_NODE_OUTPUT);

		assertEquals("查询所有用户信息", output(execution).getCanonicalQuery());
		ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
		verify(llmService).callUser(prompt.capture());
		assertTrue(prompt.getValue().contains("之前查询了订单表"));
	}

	@Test
	void apply_withUserSteering_includesSteeringInPrompt() throws Exception {
		OverAllState state = createTestState();
		state.registerKeyAndStrategy(USER_STEERING, new ReplaceStrategy());
		state.updateState(Map.of(INPUT_KEY, "查询销售额", EVIDENCE, "e", USER_STEERING,
				List.of(Map.of("seq", 1, "text", "销售额要扣掉退款"))));
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse("{\"canonical_query\":\"查询净销售额\"}")));

		execute(queryEnhanceNode.apply(state), QUERY_ENHANCE_NODE_OUTPUT);

		ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
		verify(llmService).callUser(prompt.capture());
		assertTrue(prompt.getValue().contains("<user_steering>"));
		assertTrue(prompt.getValue().contains("销售额要扣掉退款"));
	}

	@Test
	void apply_withoutMultiTurnContext_usesDefaultContext() throws Exception {
		OverAllState state = createTestState();
		state.updateState(Map.of(INPUT_KEY, "查询用户信息", EVIDENCE, "evidence data"));
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse("{\"canonical_query\":\"查询用户信息\"}")));

		NodeExecution execution = execute(queryEnhanceNode.apply(state), QUERY_ENHANCE_NODE_OUTPUT);

		assertEquals("查询用户信息", output(execution).getCanonicalQuery());
		ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
		verify(llmService).callUser(prompt.capture());
		assertTrue(prompt.getValue().contains("(无)"));
	}

	@Test
	void apply_multipleResponseChunks_parsesCombinedJson() throws Exception {
		OverAllState state = createTestState();
		state.updateState(Map.of(INPUT_KEY, "查询用户", EVIDENCE, "evidence"));
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse("{\"canonical_query\":"),
					ChatResponseUtil.createPureResponse("\"查询所有用户\"}")));

		NodeExecution execution = execute(queryEnhanceNode.apply(state), QUERY_ENHANCE_NODE_OUTPUT);

		assertEquals("查询所有用户", output(execution).getCanonicalQuery());
	}

	@Test
	void apply_emptyInput_throwsIllegalStateException() {
		OverAllState state = createTestState();
		state.updateState(Map.of(EVIDENCE, "evidence"));

		IllegalStateException exception = assertThrows(IllegalStateException.class,
				() -> queryEnhanceNode.apply(state));
		assertEquals("State key not found: " + INPUT_KEY, exception.getMessage());
	}

	@Test
	void apply_unparseableResponse_returnsEmptyFinalState() throws Exception {
		OverAllState state = createTestState();
		state.updateState(Map.of(INPUT_KEY, "长查询内容测试", EVIDENCE, "evidence data"));
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse("response text")));
		when(llmService.toStringFlux(any())).thenCallRealMethod();

		NodeExecution execution = execute(queryEnhanceNode.apply(state), QUERY_ENHANCE_NODE_OUTPUT);

		assertTrue(execution.finalResult().isEmpty());
		verify(llmService, times(4)).callUser(anyString());
	}

	private QueryEnhanceOutputDTO output(NodeExecution execution) {
		return (QueryEnhanceOutputDTO) execution.finalResult().get(QUERY_ENHANCE_NODE_OUTPUT);
	}

	private static final String FOLLOW_UP_OUTPUT = "{\"understanding\":\"在第 1 轮基础上加华东条件\","
			+ "\"canonical_query\":\"统计 2025 年华东地区各月销售额\",\"expanded_queries\":[\"a\"],"
			+ "\"follow_up\":{\"based_on_turn\":1,\"changes\":[{\"type\":\"ADD_FILTER\",\"value\":\"地区 = 华东\"}],"
			+ "\"needs_new_data\":false,\"about_previous_result\":false}}";

	private OverAllState followUpState(boolean forced, List<Map<String, Object>> turns) {
		OverAllState state = createTestState();
		state.registerKeyAndStrategy(FOLLOW_UP_TURNS, new ReplaceStrategy());
		state.registerKeyAndStrategy(FOLLOW_UP_FORCED, new ReplaceStrategy());
		state.registerKeyAndStrategy(FOLLOW_UP_DECISION, new ReplaceStrategy());
		state.updateState(Map.of(INPUT_KEY, "只看华东的", EVIDENCE, "e", MULTI_TURN_CONTEXT, "第 1 轮问：2025 年各月的销售额是多少？",
				FOLLOW_UP_TURNS, turns, FOLLOW_UP_FORCED, forced));
		return state;
	}

	private static List<Map<String, Object>> oneTurn(boolean reusable) {
		Map<String, Object> turn = new java.util.HashMap<>();
		turn.put("turnNo", 1);
		turn.put("turnId", "turn-a");
		turn.put("reusable", reusable);
		turn.put("reason", reusable ? null : "那一轮没有执行成功的 SQL");
		return List.of(turn);
	}

	@Test
	void apply_followUp_readsOnlyTheHistoryAndDecidesTheRoute() throws Exception {
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse(FOLLOW_UP_OUTPUT)));

		NodeExecution execution = execute(queryEnhanceNode.apply(followUpState(false, oneTurn(true))),
				QUERY_ENHANCE_NODE_OUTPUT);

		ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
		verify(llmService).callUser(prompt.capture());
		// 多轮历史在当前时间之前，轮次索引不进 prompt
		String text = prompt.getValue();
		assertTrue(text.indexOf("第 1 轮问：2025 年各月的销售额是多少？") < text.lastIndexOf("当前时间："));
		assertTrue(!text.contains("turn-a") && !text.contains("追问候选"));
		FollowUpDecision decision = (FollowUpDecision) execution.finalResult().get(FOLLOW_UP_DECISION);
		assertEquals("R-REFINE", decision.getRule());
		assertEquals("turn-a", decision.getParentTurnId());
		assertEquals(FollowUpDecision.EXECUTED_REUSE, decision.getExecuted());
		assertEquals("在第 1 轮基础上加华东条件", output(execution).getUnderstanding());
	}

	@Test
	void apply_baseTurnNotReusable_runsTheFullFlowWithTheReason() throws Exception {
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse(FOLLOW_UP_OUTPUT)));

		NodeExecution execution = execute(queryEnhanceNode.apply(followUpState(false, oneTurn(false))),
				QUERY_ENHANCE_NODE_OUTPUT);

		FollowUpDecision decision = (FollowUpDecision) execution.finalResult().get(FOLLOW_UP_DECISION);
		assertEquals("REFINE", decision.getType());
		assertEquals(FollowUpDecision.EXECUTED_FULL, decision.getExecuted());
		assertEquals("第 1 轮不能复用：那一轮没有执行成功的 SQL", decision.getFallback());
	}

	@Test
	void apply_shadowMode_recordsRefineButRunsTheFullFlow() throws Exception {
		properties.getFollowUp().setReuseEnabled(false);
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse(FOLLOW_UP_OUTPUT)));

		NodeExecution execution = execute(queryEnhanceNode.apply(followUpState(false, oneTurn(true))),
				QUERY_ENHANCE_NODE_OUTPUT);

		FollowUpDecision decision = (FollowUpDecision) execution.finalResult().get(FOLLOW_UP_DECISION);
		assertEquals("REFINE", decision.getType());
		assertEquals(FollowUpDecision.EXECUTED_FULL, decision.getExecuted());
	}

	@Test
	void apply_forceNew_isNewAndUserForced() throws Exception {
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse(FOLLOW_UP_OUTPUT)));

		NodeExecution execution = execute(queryEnhanceNode.apply(followUpState(true, List.of())),
				QUERY_ENHANCE_NODE_OUTPUT);

		FollowUpDecision decision = (FollowUpDecision) execution.finalResult().get(FOLLOW_UP_DECISION);
		assertEquals("R-NEW", decision.getRule());
		assertTrue(decision.isUserForced());
	}

	@Test
	void apply_noCompletedTurns_writesNoDecision() throws Exception {
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse(FOLLOW_UP_OUTPUT)));

		NodeExecution execution = execute(queryEnhanceNode.apply(followUpState(false, List.of())),
				QUERY_ENHANCE_NODE_OUTPUT);

		assertTrue(!execution.finalResult().containsKey(FOLLOW_UP_DECISION));
	}

}
