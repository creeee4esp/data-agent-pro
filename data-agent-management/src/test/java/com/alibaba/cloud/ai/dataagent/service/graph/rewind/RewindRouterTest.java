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
package com.alibaba.cloud.ai.dataagent.service.graph.rewind;

import com.alibaba.cloud.ai.dataagent.prompt.PromptLoader;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmCallContext;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import io.opentelemetry.context.Context;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.INPUT_KEY;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.QUERY_ENHANCE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_NODE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RewindRouterTest {

	private LlmService llmService;

	private DataAgentProperties properties;

	private RewindRouter router;

	private List<RewindCandidate> candidates;

	private Map<String, Object> state;

	@BeforeEach
	void setUp() {
		llmService = mock(LlmService.class);
		properties = new DataAgentProperties();
		router = new RewindRouter(llmService, properties);
		candidates = Arrays.asList(candidate("C1", QUERY_ENHANCE_NODE, "理解问题", false),
				candidate("C2", PLANNER_NODE, "制定计划", false),
				candidate("C3", SQL_GENERATE_NODE, "第 1 步：生成 SQL（当前步骤，不回退）", true));
		state = new HashMap<>();
		state.put(INPUT_KEY, "上个月销售额");
	}

	@AfterEach
	void tearDown() {
		PromptLoader.clearCache();
	}

	private static RewindCandidate candidate(String id, String node, String label, boolean current) {
		return RewindCandidate.builder().id(id).nodeId(node).label(label).current(current).build();
	}

	private void modelAnswers(String json) {
		when(llmService.callUser(anyString(), any())).thenReturn(Flux.just(ChatResponseUtil.createPureResponse(json)));
	}

	@Test
	void validAnswer_returnsThatCandidateAndReason() {
		modelAnswers("{\"target\":\"C1\",\"reason\":\"改了销售额口径\"}");

		RewindChoice choice = router.decide(candidates, state, Collections.emptyList(), "扣掉退款", null);

		assertSame(candidates.get(0), choice.getCandidate());
		assertEquals("改了销售额口径", choice.getReason());
	}

	@Test
	void prompt_listsEveryCandidateWithResponsibility_andTheHints() {
		modelAnswers("{\"target\":\"C3\",\"reason\":\"ok\"}");

		router.decide(candidates, state, Collections.singletonList("只看华东区"), "扣掉退款", null);

		ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
		verify(llmService).callUser(prompt.capture(), any());
		String text = prompt.getValue();
		assertTrue(text.contains("C1 | 理解问题 | 职责："), text);
		assertTrue(text.contains("C2 | 制定计划"), text);
		assertTrue(text.contains("C3 | 第 1 步：生成 SQL"), text);
		assertTrue(text.contains(NodeNames.responsibility(PLANNER_NODE)), text);
		assertTrue(text.contains("扣掉退款") && text.contains("只看华东区") && text.contains("上个月销售额"), text);
	}

	@Test
	void callsTheModelUnderTheRouterNodeId() {
		AtomicReference<String> nodeId = new AtomicReference<>();
		when(llmService.callUser(anyString(), any())).thenAnswer(invocation -> {
			nodeId.set(LlmCallContext.nodeId(Context.current()));
			return Flux.just(ChatResponseUtil.createPureResponse("{\"target\":\"C3\",\"reason\":\"ok\"}"));
		});

		router.decide(candidates, state, Collections.emptyList(), "x", null);

		assertEquals(RewindRouter.NODE_ID, nodeId.get());
	}

	@Test
	void unknownTarget_notJson_orError_fallBackToCurrent() {
		modelAnswers("{\"target\":\"C9\",\"reason\":\"?\"}");
		assertSame(candidates.get(2), router.decide(candidates, state, null, "x", null).getCandidate());

		modelAnswers("not json");
		RewindChoice notJson = router.decide(candidates, state, null, "x", null);
		assertSame(candidates.get(2), notJson.getCandidate());
		assertEquals(RewindChoice.FALLBACK_REASON, notJson.getReason());

		when(llmService.callUser(anyString(), any())).thenReturn(Flux.error(new RuntimeException("boom")));
		assertSame(candidates.get(2), router.decide(candidates, state, null, "x", null).getCandidate());
	}

	@Test
	void timeout_fallsBackToCurrent() {
		properties.getRunControl().setRouterTimeout(Duration.ofMillis(100));
		when(llmService.callUser(anyString(), any())).thenReturn(Flux.never());

		RewindChoice choice = router.decide(candidates, state, null, "x", null);

		assertSame(candidates.get(2), choice.getCandidate());
		assertEquals(RewindChoice.FALLBACK_REASON, choice.getReason());
	}

	@Test
	void singleCandidate_doesNotCallTheModel() {
		RewindChoice choice = router.decide(Collections.singletonList(candidates.get(2)), state, null, "x", null);

		assertSame(candidates.get(2), choice.getCandidate());
		verifyNoInteractions(llmService);
	}

}
