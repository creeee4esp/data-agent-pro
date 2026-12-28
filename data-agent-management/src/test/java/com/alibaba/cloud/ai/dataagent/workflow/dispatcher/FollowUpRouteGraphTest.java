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
package com.alibaba.cloud.ai.dataagent.workflow.dispatcher;

import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;
import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 在真实的图框架里，用替身节点和真实的分发器走一遍追问的路线（spec 6.9 图测试）：复用跳过表召回、选表和可行性评估；
 * 沿用的表不够时回到表召回，选表节点能读到缺少什么，而且只兜底一次。
 */
class FollowUpRouteGraphTest {

	private final List<String> visited = Collections.synchronizedList(new ArrayList<>());

	private final List<String> adviceSeenBySelector = Collections.synchronizedList(new ArrayList<>());

	private com.alibaba.cloud.ai.graph.action.AsyncNodeAction visit(String node, Map<String, Object> output) {
		return node_async(state -> {
			visited.add(node);
			return output;
		});
	}

	private CompiledGraph graph(String executed, boolean reusedTablesInsufficient) throws Exception {
		KeyStrategyFactory keys = () -> {
			Map<String, KeyStrategy> map = new HashMap<>();
			for (String key : List.of(QUERY_ENHANCE_NODE_OUTPUT, FOLLOW_UP_DECISION, FOLLOW_UP_BASE,
					TABLE_RELATION_OUTPUT, SQL_GENERATE_OUTPUT, SQL_GENERATE_SCHEMA_MISSING_ADVICE,
					SQL_GENERATE_COUNT)) {
				map.put(key, KeyStrategy.REPLACE);
			}
			return map;
		};
		QueryEnhanceOutputDTO enhanced = new QueryEnhanceOutputDTO();
		enhanced.setCanonicalQuery("统计 2025 年华东地区各月销售额");
		enhanced.setExpandedQueries(List.of("q"));
		FollowUpDecision decision = new FollowUpDecision();
		decision.setExecuted(executed);
		DataAgentProperties properties = new DataAgentProperties();

		StateGraph graph = new StateGraph("follow-up-route", keys)
			.addNode(QUERY_ENHANCE_NODE,
					visit(QUERY_ENHANCE_NODE,
							Map.of(QUERY_ENHANCE_NODE_OUTPUT, enhanced, FOLLOW_UP_DECISION, decision)))
			.addNode(TURN_REUSE_NODE,
					visit(TURN_REUSE_NODE, Map.of(TABLE_RELATION_OUTPUT, "reused", FOLLOW_UP_BASE, "第 1 轮的 SQL")))
			.addNode(SCHEMA_RECALL_NODE, visit(SCHEMA_RECALL_NODE, Map.of()))
			.addNode(TABLE_RELATION_NODE, node_async(state -> {
				visited.add(TABLE_RELATION_NODE);
				adviceSeenBySelector.add(state.value(SQL_GENERATE_SCHEMA_MISSING_ADVICE, "(无)"));
				return Map.of(TABLE_RELATION_OUTPUT, "selected");
			}))
			.addNode(FEASIBILITY_ASSESSMENT_NODE, visit(FEASIBILITY_ASSESSMENT_NODE, Map.of()))
			.addNode(PLANNER_NODE, visit(PLANNER_NODE, Map.of()))
			// SQL 生成的替身：有 FOLLOW_UP_BASE 且设定为表不够时，按 SqlGenerateNode 的兜底写法输出
			.addNode(SQL_GENERATE_NODE, node_async(state -> {
				visited.add(SQL_GENERATE_NODE);
				if (reusedTablesInsufficient && !state.value(FOLLOW_UP_BASE, "").isEmpty()) {
					return Map.of(SQL_GENERATE_OUTPUT, SCHEMA_INSUFFICIENT_MARKER, SQL_GENERATE_SCHEMA_MISSING_ADVICE,
							"缺少退款金额", FOLLOW_UP_BASE, "", SQL_GENERATE_COUNT, 0);
				}
				return Map.of(SQL_GENERATE_OUTPUT, "SELECT 1", SQL_GENERATE_COUNT, 1);
			}))
			.addNode(SQL_GUARD_NODE, visit(SQL_GUARD_NODE, Map.of()))
			.addEdge(START, QUERY_ENHANCE_NODE)
			.addConditionalEdges(QUERY_ENHANCE_NODE, edge_async(new QueryEnhanceDispatcher()),
					Map.of(SCHEMA_RECALL_NODE, SCHEMA_RECALL_NODE, TURN_REUSE_NODE, TURN_REUSE_NODE, END, END))
			.addConditionalEdges(TURN_REUSE_NODE, edge_async(new TurnReuseDispatcher()),
					Map.of(PLANNER_NODE, PLANNER_NODE, SCHEMA_RECALL_NODE, SCHEMA_RECALL_NODE))
			.addEdge(SCHEMA_RECALL_NODE, TABLE_RELATION_NODE)
			.addEdge(TABLE_RELATION_NODE, FEASIBILITY_ASSESSMENT_NODE)
			.addEdge(FEASIBILITY_ASSESSMENT_NODE, PLANNER_NODE)
			.addEdge(PLANNER_NODE, SQL_GENERATE_NODE)
			.addConditionalEdges(SQL_GENERATE_NODE, edge_async(new SqlGenerateDispatcher(properties)),
					Map.of(SQL_GENERATE_NODE, SQL_GENERATE_NODE, END, END, SQL_GUARD_NODE, SQL_GUARD_NODE,
							SCHEMA_RECALL_NODE, SCHEMA_RECALL_NODE))
			.addEdge(SQL_GUARD_NODE, END);
		return graph.compile(CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(MemorySaver.builder().build()).build())
			.build());
	}

	private OverAllState run(CompiledGraph graph) throws Exception {
		return graph.invoke(Map.of(), RunnableConfig.builder().threadId("g1").build()).orElseThrow();
	}

	@Test
	void reuseRoute_skipsSchemaRecallTableRelationAndFeasibility() throws Exception {
		OverAllState state = run(graph(FollowUpDecision.EXECUTED_REUSE, false));

		assertEquals(List.of(QUERY_ENHANCE_NODE, TURN_REUSE_NODE, PLANNER_NODE, SQL_GENERATE_NODE, SQL_GUARD_NODE),
				visited);
		assertEquals("reused", state.value(TABLE_RELATION_OUTPUT, ""));
	}

	@Test
	void fullRoute_isUnchanged() throws Exception {
		run(graph(FollowUpDecision.EXECUTED_FULL, false));

		assertEquals(List.of(QUERY_ENHANCE_NODE, SCHEMA_RECALL_NODE, TABLE_RELATION_NODE, FEASIBILITY_ASSESSMENT_NODE,
				PLANNER_NODE, SQL_GENERATE_NODE, SQL_GUARD_NODE), visited);
	}

	@Test
	void insufficientReusedTables_fallBackOnceAndTheSelectorSeesWhatIsMissing() throws Exception {
		OverAllState state = run(graph(FollowUpDecision.EXECUTED_REUSE, true));

		assertEquals(List.of(QUERY_ENHANCE_NODE, TURN_REUSE_NODE, PLANNER_NODE, SQL_GENERATE_NODE, SCHEMA_RECALL_NODE,
				TABLE_RELATION_NODE, FEASIBILITY_ASSESSMENT_NODE, PLANNER_NODE, SQL_GENERATE_NODE, SQL_GUARD_NODE),
				visited);
		assertEquals(List.of("缺少退款金额"), adviceSeenBySelector);
		assertEquals("selected", state.value(TABLE_RELATION_OUTPUT, ""));
	}

}
