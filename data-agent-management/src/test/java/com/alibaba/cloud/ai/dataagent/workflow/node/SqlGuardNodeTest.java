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

import static com.alibaba.cloud.ai.dataagent.constant.Constant.AGENT_ID;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.DB_DIALECT_TYPE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SEMANTIC_CONSISTENCY_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GUARD_NODE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_REGENERATE_REASON;
import static com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.execute;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import com.alibaba.cloud.ai.dataagent.dto.datasource.SqlRetryDto;
import com.alibaba.cloud.ai.dataagent.entity.AgentDatasource;
import com.alibaba.cloud.ai.dataagent.service.datasource.AgentDatasourceService;
import com.alibaba.cloud.ai.dataagent.support.GraphNodeTestSupport.NodeExecution;
import com.alibaba.cloud.ai.dataagent.workflow.dispatcher.SqlGuardDispatcher;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class SqlGuardNodeTest {

	@Mock
	private AgentDatasourceService agentDatasourceService;

	private SqlGuardNode node;

	@BeforeEach
	void setUp() {
		node = new SqlGuardNode(agentDatasourceService);
	}

	private OverAllState state(String sql) {
		OverAllState state = new OverAllState();
		for (String key : new String[] { SQL_GENERATE_OUTPUT, DB_DIALECT_TYPE, AGENT_ID, SQL_GUARD_NODE_OUTPUT,
				SQL_REGENERATE_REASON }) {
			state.registerKeyAndStrategy(key, new ReplaceStrategy());
		}
		Map<String, Object> input = new HashMap<>();
		input.put(SQL_GENERATE_OUTPUT, sql);
		input.put(DB_DIALECT_TYPE, "MySQL");
		input.put(AGENT_ID, "7");
		state.updateState(input);
		return state;
	}

	private void bindTables(String... tables) {
		AgentDatasource datasource = new AgentDatasource();
		datasource.setSelectTables(Arrays.asList(tables));
		when(agentDatasourceService.getCurrentAgentDatasource(7L)).thenReturn(datasource);
	}

	@Test
	void passingSqlGoesToSemanticCheck() throws Exception {
		bindTables("trade_order");
		OverAllState state = state("SELECT COUNT(*) FROM trade_order");

		NodeExecution execution = execute(node.apply(state), SQL_GUARD_NODE_OUTPUT);

		assertThat(execution.finalResult().get(SQL_GUARD_NODE_OUTPUT)).isEqualTo(true);
		assertThat(execution.finalResult()).doesNotContainKey(SQL_REGENERATE_REASON);
		state.updateState(execution.finalResult());
		assertThat(new SqlGuardDispatcher().apply(state)).isEqualTo(SEMANTIC_CONSISTENCY_NODE);
	}

	@Test
	void rejectedSqlGoesBackToGenerationWithReason() throws Exception {
		bindTables("trade_order");
		OverAllState state = state("SELECT * FROM hr_salary");

		NodeExecution execution = execute(node.apply(state), SQL_GUARD_NODE_OUTPUT);

		assertThat(execution.finalResult().get(SQL_GUARD_NODE_OUTPUT)).isEqualTo(false);
		SqlRetryDto retry = (SqlRetryDto) execution.finalResult().get(SQL_REGENERATE_REASON);
		assertThat(retry.guardFail()).isTrue();
		assertThat(retry.sqlExecuteFail()).isFalse();
		assertThat(retry.reason()).contains("TABLE_NOT_ALLOWED", "hr_salary");
		assertThat(execution.streamedText()).contains("hr_salary");
		state.updateState(execution.finalResult());
		assertThat(new SqlGuardDispatcher().apply(state)).isEqualTo(SQL_GENERATE_NODE);
	}

	@Test
	void agentWithoutDatasourceIsRejected() throws Exception {
		when(agentDatasourceService.getCurrentAgentDatasource(7L))
			.thenThrow(new IllegalStateException("Agent 7 has no active datasource"));

		NodeExecution execution = execute(node.apply(state("SELECT 1 FROM trade_order")), SQL_GUARD_NODE_OUTPUT);

		SqlRetryDto retry = (SqlRetryDto) execution.finalResult().get(SQL_REGENERATE_REASON);
		assertThat(retry.reason()).contains("NO_TABLES_BOUND");
	}

	@Test
	void agentWithNoSelectedTablesIsRejected() throws Exception {
		AgentDatasource datasource = new AgentDatasource();
		datasource.setSelectTables(Collections.<String>emptyList());
		when(agentDatasourceService.getCurrentAgentDatasource(7L)).thenReturn(datasource);

		NodeExecution execution = execute(node.apply(state("SELECT 1 FROM trade_order")), SQL_GUARD_NODE_OUTPUT);

		assertThat(execution.finalResult().get(SQL_GUARD_NODE_OUTPUT)).isEqualTo(false);
	}

}
