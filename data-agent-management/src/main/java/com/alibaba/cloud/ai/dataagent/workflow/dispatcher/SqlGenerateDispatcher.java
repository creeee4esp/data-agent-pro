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
package com.alibaba.cloud.ai.dataagent.workflow.dispatcher;

import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.EdgeAction;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Optional;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;
import static com.alibaba.cloud.ai.graph.StateGraph.END;

/**
 * @author zhangshenghang
 */
@Slf4j
@Component
@AllArgsConstructor
public class SqlGenerateDispatcher implements EdgeAction {

	private final DataAgentProperties properties;

	@Override
	public String apply(OverAllState state) {
		Optional<Object> optional = state.value(SQL_GENERATE_OUTPUT);
		if (optional.isEmpty()) {
			int currentCount = state.value(SQL_GENERATE_COUNT, properties.getMaxSqlRetryCount());
			// 生成失败，重新生成
			if (currentCount < properties.getMaxSqlRetryCount()) {
				log.info("SQL 生成失败，开始重试，当前次数: {}", currentCount);
				return SQL_GENERATE_NODE;
			}
			log.error("SQL 生成失败，达到最大重试次数，说明原因后结束");
			return STOP_EXPLAIN_NODE;
		}
		String sqlGenerateOutput = (String) optional.get();
		log.debug("SQL 生成结果: {}", sqlGenerateOutput);

		if (END.equals(sqlGenerateOutput)) {
			// SQL 生成次数用完、或修复结果和失败的 SQL 相同：由模型说明原因（spec 4.3）
			log.info("SQL 生成没能继续，说明原因后结束");
			return STOP_EXPLAIN_NODE;
		}
		else if (SCHEMA_INSUFFICIENT_MARKER.equals(sqlGenerateOutput)) {
			log.info("沿用的表不够，回到表召回走完整流程: {}", SCHEMA_RECALL_NODE);
			return SCHEMA_RECALL_NODE;
		}
		else {
			log.info("SQL生成成功，进入语义一致性检查节点: {}", SQL_GUARD_NODE);
			return SQL_GUARD_NODE;
		}
	}

}
