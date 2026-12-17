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
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GENERATE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_GUARD_NODE_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SQL_REGENERATE_REASON;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.dataagent.dto.datasource.SqlRetryDto;
import com.alibaba.cloud.ai.dataagent.entity.AgentDatasource;
import com.alibaba.cloud.ai.dataagent.service.datasource.AgentDatasourceService;
import com.alibaba.cloud.ai.dataagent.service.sql.guard.SqlCheckResult;
import com.alibaba.cloud.ai.dataagent.service.sql.guard.SqlFeedback;
import com.alibaba.cloud.ai.dataagent.service.sql.guard.SqlGuard;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/**
 * SQL 安全校验节点：位于 SQL 生成之后、语义一致性校验之前。不调用大模型。
 * <p>
 * 用 {@link SqlGuard} 检查生成的 SQL（单条只读查询、无未替换占位符、只访问智能体绑定的表）。未通过时写入
 * {@link SqlRetryDto#guard(String)}，由 SqlGuardDispatcher 打回 SQL 生成节点，模型重写时能看到违规原因。
 */
@Slf4j
@Component
@AllArgsConstructor
public class SqlGuardNode implements NodeAction {

	private final AgentDatasourceService agentDatasourceService;

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		String sql = StateUtil.getStringValue(state, SQL_GENERATE_OUTPUT, "");
		String dialect = StateUtil.getStringValue(state, DB_DIALECT_TYPE, "");
		String agentId = StateUtil.getStringValue(state, AGENT_ID, "");

		SqlCheckResult check = SqlGuard.check(sql, dialect, allowedTables(agentId));
		Map<String, Object> result = new HashMap<>();
		result.put(SQL_GUARD_NODE_OUTPUT, check.passed());
		Flux<ChatResponse> details = Flux.empty();
		if (!check.passed()) {
			String reason = SqlFeedback.guardRejected(check);
			log.warn("SQL rejected by guard: {}, SQL: {}", check.getViolations().get(0).getCode(), sql);
			result.put(SQL_REGENERATE_REASON, SqlRetryDto.guard(reason));
			details = Flux.just(ChatResponseUtil.createResponse(reason));
		}

		Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGeneratorWithMessages(this.getClass(),
				state, "开始SQL安全校验", check.passed() ? "SQL安全校验通过" : "SQL安全校验未通过，准备重新生成", ignored -> result, details);
		return Map.of(SQL_GUARD_NODE_OUTPUT, generator);
	}

	/** 智能体当前数据源上勾选的表；没有可用数据源时为空（校验会拒绝）。 */
	private List<String> allowedTables(String agentId) {
		try {
			AgentDatasource datasource = agentDatasourceService.getCurrentAgentDatasource(Long.valueOf(agentId));
			return datasource.getSelectTables() == null ? Collections.<String>emptyList()
					: datasource.getSelectTables();
		}
		catch (IllegalStateException | NumberFormatException e) {
			log.warn("No active datasource for agent {}: {}", agentId, e.getMessage());
			return Collections.emptyList();
		}
	}

}
