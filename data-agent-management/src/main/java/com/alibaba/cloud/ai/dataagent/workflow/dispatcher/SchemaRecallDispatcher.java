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

import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.EdgeAction;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;

import java.util.List;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.STOP_EXPLAIN_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.STOP_REASON;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.TABLE_DOCUMENTS_FOR_SCHEMA_OUTPUT;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.TABLE_RELATION_NODE;
import static com.alibaba.cloud.ai.graph.StateGraph.END;

@Slf4j
public class SchemaRecallDispatcher implements EdgeAction {

	@Override
	public String apply(OverAllState state) throws Exception {
		List<Document> tableDocuments = StateUtil.getDocumentList(state, TABLE_DOCUMENTS_FOR_SCHEMA_OUTPUT);
		if (tableDocuments != null && !tableDocuments.isEmpty())
			return TABLE_RELATION_NODE;
		// 数据源已初始化、只是没找到相关的表：由模型说明原因；没有数据源或没初始化：固定提示已写好，直接结束
		if (state.value(STOP_REASON).isPresent()) {
			log.info("No relevant table documents found, explaining the stop");
			return STOP_EXPLAIN_NODE;
		}
		log.info("No table documents found, ending conversation");
		return END;
	}

}
