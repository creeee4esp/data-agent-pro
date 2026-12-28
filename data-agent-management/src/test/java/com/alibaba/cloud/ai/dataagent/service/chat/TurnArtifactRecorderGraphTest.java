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

import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;
import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 在真实的图框架里跑 {@link TurnArtifactRecorder}：确认 before() 拿到的是节点执行前的状态、after() 拿到的是节点写入后的状态。
 * 记录器判断 SQL 步骤是否成功就靠这一点。
 */
class TurnArtifactRecorderGraphTest {

	private static final String PLAN_JSON = """
			{"thought_process":"两步","execution_plan":[
			  {"step":1,"tool_to_use":"SQL_GENERATE_NODE","tool_parameters":{"instruction":"第一步"}},
			  {"step":2,"tool_to_use":"SQL_GENERATE_NODE","tool_parameters":{"instruction":"第二步"}}]}
			""";

	@Test
	@SuppressWarnings("unchecked")
	void recordsPlanAndEachSuccessfulSqlStep() throws Exception {
		TurnArtifactService artifactService = mock(TurnArtifactService.class);
		TurnArtifactRecorder recorder = new TurnArtifactRecorder(artifactService, mock(TurnService.class),
				new DataAgentProperties());

		KeyStrategyFactory keys = () -> {
			Map<String, KeyStrategy> map = new HashMap<>();
			for (String key : List.of(TURN_ID, PLANNER_NODE_OUTPUT, PLAN_CURRENT_STEP, SQL_GENERATE_OUTPUT,
					SQL_EXECUTE_NODE_OUTPUT)) {
				map.put(key, KeyStrategy.REPLACE);
			}
			return map;
		};
		StateGraph graph = new StateGraph("recorder-flow", keys)
			.addNode(PLANNER_NODE, node_async(state -> Map.of(PLANNER_NODE_OUTPUT, PLAN_JSON, PLAN_CURRENT_STEP, 1)))
			.addNode(SQL_GENERATE_NODE,
					node_async(state -> Map.of(SQL_GENERATE_OUTPUT, "SELECT " + state.value(PLAN_CURRENT_STEP, 1))))
			.addNode(SQL_EXECUTE_NODE, node_async(state -> {
				int step = state.value(PLAN_CURRENT_STEP, 1);
				Map<String, String> results = new HashMap<>(state.value(SQL_EXECUTE_NODE_OUTPUT, Map.of()));
				results.put("step_" + step, "{\"column\":[\"n\"],\"data\":[{\"n\":\"" + step + "\"}]}");
				return Map.of(PLAN_CURRENT_STEP, step + 1, SQL_EXECUTE_NODE_OUTPUT, results);
			}))
			.addEdge(START, PLANNER_NODE)
			.addEdge(PLANNER_NODE, SQL_GENERATE_NODE)
			.addEdge(SQL_GENERATE_NODE, SQL_EXECUTE_NODE)
			.addConditionalEdges(SQL_EXECUTE_NODE,
					com.alibaba.cloud.ai.graph.action.AsyncEdgeAction
						.edge_async(state -> state.value(PLAN_CURRENT_STEP, 1) <= 2 ? SQL_GENERATE_NODE : END),
					Map.of(SQL_GENERATE_NODE, SQL_GENERATE_NODE, END, END));
		CompiledGraph compiled = graph.compile(CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(MemorySaver.builder().build()).build())
			.withLifecycleListener(recorder)
			.build());

		compiled.invoke(Map.of(TURN_ID, "turn-1"), RunnableConfig.builder().threadId("g1").build());

		verify(artifactService).clearSteps("turn-1");
		verify(artifactService).save(eq("turn-1"), eq(ArtifactKind.PLAN), eq(0), any());
		for (int step = 1; step <= 2; step++) {
			ArgumentCaptor<Object> sql = ArgumentCaptor.forClass(Object.class);
			verify(artifactService).save(eq("turn-1"), eq(ArtifactKind.SQL), eq(step), sql.capture());
			assertEquals("SELECT " + step, ((Map<String, Object>) sql.getValue()).get("sql"));
			ArgumentCaptor<Object> result = ArgumentCaptor.forClass(Object.class);
			verify(artifactService).save(eq("turn-1"), eq(ArtifactKind.RESULT), eq(step), result.capture());
			assertEquals(List.of(List.of(String.valueOf(step))), ((Map<String, Object>) result.getValue()).get("rows"));
		}
		verify(artifactService, never()).save(eq("turn-1"), eq(ArtifactKind.SQL), eq(3), any());
	}

}
