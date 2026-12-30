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

import com.alibaba.cloud.ai.dataagent.common.TestFixtures;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.NodeExecution;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;
import static com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.execute;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StopExplainNodeTest {

	@Mock
	private LlmService llmService;

	private StopExplainNode node;

	@BeforeEach
	void setUp() {
		node = new StopExplainNode(llmService);
	}

	private static OverAllState state(Map<String, Object> values) {
		OverAllState state = new OverAllState();
		for (String key : List.of(INPUT_KEY, QUERY_ENHANCE_NODE_OUTPUT, MULTI_TURN_CONTEXT, STOP_REASON, EVIDENCE_ITEMS,
				TABLE_RELATION_OUTPUT, USER_STEERING, FINAL_ANSWER, SQL_GENERATE_COUNT, PLAN_VALIDATION_STATUS,
				PLAN_VALIDATION_ERROR)) {
			state.registerKeyAndStrategy(key, new ReplaceStrategy());
		}
		state.updateState(values);
		return state;
	}

	@Test
	void modelAnswerBecomesFinalAnswer() throws Exception {
		OverAllState state = state(Map.of(INPUT_KEY, "上个月的 KMV 是多少", QUERY_ENHANCE_NODE_OUTPUT,
				TestFixtures.createQueryEnhanceDTO("统计 2025-11 的 KMV"), STOP_REASON,
				StopReasons.of(SCHEMA_RECALL_NODE, StopReasons.NO_RELEVANT_TABLE, "统计 2025-11 的 KMV"), EVIDENCE_ITEMS,
				List.of(Map.of("kind", "businessTerm", "id", 1, "name", "GMV"),
						Map.of("kind", "businessTerm", "id", 2, "name", "GMV")),
				USER_STEERING, List.of(Map.of("seq", 1, "text", "只看华东"))));
		when(llmService.callUser(anyString()))
			.thenReturn(Flux.just(ChatResponseUtil.createPureResponse("没有找到 KMV 相关的表。KMV 指什么？")));

		NodeExecution execution = execute(node.apply(state), FINAL_ANSWER);

		assertEquals("没有找到 KMV 相关的表。KMV 指什么？", execution.finalResult().get(FINAL_ANSWER));
		ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
		verify(llmService).callUser(prompt.capture());
		assertTrue(prompt.getValue().contains("查找数据表：没有找到和问题相关的数据表"));
		assertTrue(prompt.getValue().contains("上个月的 KMV 是多少"));
		// 知识名称去重
		assertTrue(prompt.getValue().contains("GMV"));
		assertTrue(!prompt.getValue().contains("GMV；GMV"));
		assertTrue(prompt.getValue().contains("只看华东"));
		Map<?, ?> reason = (Map<?, ?>) execution.finalResult().get(STOP_REASON);
		assertEquals(StopReasons.NO_RELEVANT_TABLE, reason.get("reason"));
	}

	@Test
	void modelFailureFallsBackToTemplate() throws Exception {
		OverAllState state = state(Map.of(INPUT_KEY, "q", QUERY_ENHANCE_NODE_OUTPUT,
				TestFixtures.createQueryEnhanceDTO("q"), SQL_GENERATE_COUNT, 3));
		when(llmService.callUser(anyString())).thenReturn(Flux.error(new IllegalStateException("model down")));

		NodeExecution execution = execute(node.apply(state), FINAL_ANSWER);

		assertEquals(StopExplainNode.fallbackAnswer(StopReasons.SQL_RETRY_EXHAUSTED),
				execution.finalResult().get(FINAL_ANSWER));
	}

	@Test
	void blankModelOutputFallsBackToTemplate() throws Exception {
		OverAllState state = state(Map.of(INPUT_KEY, "q", QUERY_ENHANCE_NODE_OUTPUT,
				TestFixtures.createQueryEnhanceDTO("q"), PLAN_VALIDATION_STATUS, false, PLAN_VALIDATION_ERROR, "bad"));
		when(llmService.callUser(anyString())).thenReturn(Flux.just(ChatResponseUtil.createPureResponse("  ")));

		NodeExecution execution = execute(node.apply(state), FINAL_ANSWER);

		assertTrue(execution.finalResult().get(FINAL_ANSWER).toString().contains("多次尝试都没能制定出可执行的分析计划"));
	}

}
