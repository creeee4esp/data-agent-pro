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

import com.alibaba.cloud.ai.dataagent.dto.prompt.QueryEnhanceOutputDTO;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceMapper;
import com.alibaba.cloud.ai.dataagent.service.schemalink.LinkedSchema;
import com.alibaba.cloud.ai.dataagent.service.schemalink.SchemaLinkRequest;
import com.alibaba.cloud.ai.dataagent.service.schemalink.SchemaLinker;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreService;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.alibaba.cloud.ai.dataagent.util.ChatResponseUtil;
import com.alibaba.cloud.ai.dataagent.util.FluxUtil;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;

/**
 * Schema recall node that retrieves relevant database schema information based on
 * keywords and intent.
 *
 * This node is responsible for: - Recalling relevant tables based on user input -
 * Retrieving column documents based on extracted keywords - Organizing schema information
 * for subsequent processing - Providing streaming feedback during recall process
 *
 * @author zhangshenghang
 */
@Slf4j
@Component
@AllArgsConstructor
public class SchemaRecallNode implements NodeAction {

	private final SchemaLinker schemaLinker;

	private final AgentDatasourceMapper agentDatasourceMapper;

	private final AgentVectorStoreService vectorStoreService;

	public static final String NO_DATASOURCE_ANSWER = "这个智能体还没有激活的数据源，请先在数据源管理中配置并激活数据源。";

	public static final String NOT_INITIALIZED_ANSWER = "数据源还没有初始化，请先在数据源管理中初始化数据源。如果更换过嵌入模型，也需要重新初始化。";

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {

		// get input information
		QueryEnhanceOutputDTO queryEnhanceOutputDTO = StateUtil.getObjectValue(state, QUERY_ENHANCE_NODE_OUTPUT,
				QueryEnhanceOutputDTO.class);
		String input = queryEnhanceOutputDTO.getCanonicalQuery();
		String agentId = StateUtil.getStringValue(state, AGENT_ID);

		// 查询 Agent 的激活数据源
		Integer datasourceId = agentDatasourceMapper.selectActiveDatasourceIdByAgentId(Long.valueOf(agentId));

		if (datasourceId == null) {
			log.warn("Agent {} has no active datasource", agentId);
			// 返回空结果
			String noDataSourceMessage = """
					\n 该智能体没有激活的数据源

					这可能是因为：
					1. 数据源尚未配置或关联。
					2. 所有数据源都已被禁用。
					3. 请先配置并激活数据源。
					流程已终止。
					""";

			Flux<ChatResponse> displayFlux = Flux.create(emitter -> {
				emitter.next(ChatResponseUtil.createResponse(noDataSourceMessage));
				emitter.complete();
			});

			Flux<GraphResponse<StreamingOutput>> generator = FluxUtil
				.createStreamingGeneratorWithMessages(this.getClass(), state, currentState -> {
					return Map.of(TABLE_DOCUMENTS_FOR_SCHEMA_OUTPUT, Collections.emptyList(),
							COLUMN_DOCUMENTS__FOR_SCHEMA_OUTPUT, Collections.emptyList(), FINAL_ANSWER,
							NO_DATASOURCE_ANSWER);
				}, displayFlux);

			return Map.of(SCHEMA_RECALL_NODE_OUTPUT, generator);
		}

		// Execute business logic first - recall schema information immediately
		SchemaLinkRequest linkRequest = SchemaLinkRequest.builder()
			.datasourceId(datasourceId)
			.agentId(agentId)
			.canonicalQuery(input)
			.steering(StateUtil.getSteeringTexts(state))
			.build();
		LinkedSchema linked = schemaLinker.link(linkRequest);
		List<Document> tableDocuments = linked.getTableDocuments();
		List<String> recalledTableNames = linked.getTableNames();
		List<Document> columnDocuments = linked.getColumnDocuments();
		log.info("At this SchemaRecallNode, Recall tables are: {}", recalledTableNames);

		// 没召回到表：分清是数据源没初始化（固定提示），还是这次没找到相关的表（由模型说明原因，spec 4.3）
		Map<String, Object> result = new HashMap<>();
		result.put(TABLE_DOCUMENTS_FOR_SCHEMA_OUTPUT, tableDocuments);
		result.put(COLUMN_DOCUMENTS__FOR_SCHEMA_OUTPUT, columnDocuments);
		String failMessage = null;
		if (tableDocuments.isEmpty()) {
			if (initialized(datasourceId)) {
				failMessage = "\n未检索到和问题相关的数据表。\n";
				result.put(STOP_REASON, StopReasons.of(SCHEMA_RECALL_NODE, StopReasons.NO_RELEVANT_TABLE, input));
			}
			else {
				failMessage = "\n" + NOT_INITIALIZED_ANSWER + "\n流程已终止。\n";
				result.put(FINAL_ANSWER, NOT_INITIALIZED_ANSWER);
			}
		}
		String emptyMessage = failMessage;

		Flux<ChatResponse> displayFlux = Flux.create(emitter -> {
			emitter.next(ChatResponseUtil.createResponse("开始初步召回Schema信息..."));
			emitter.next(ChatResponseUtil.createResponse(
					"初步表信息召回完成，数量: " + tableDocuments.size() + "，表名: " + String.join(", ", recalledTableNames)));
			if (emptyMessage != null) {
				emitter.next(ChatResponseUtil.createResponse(emptyMessage));
			}
			emitter.next(ChatResponseUtil.createResponse("初步Schema信息召回完成."));
			emitter.complete();
		});

		Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGeneratorWithMessages(this.getClass(),
				state, currentState -> result, displayFlux);

		// Return the processing result
		return Map.of(SCHEMA_RECALL_NODE_OUTPUT, generator);
	}

	/** 向量库里有这个数据源的表文档，说明初始化过。查询出错时按已初始化处理，交给模型说明 */
	private boolean initialized(Integer datasourceId) {
		try {
			return vectorStoreService.hasSchemaDocuments(datasourceId.toString());
		}
		catch (RuntimeException e) {
			log.warn("Failed to check whether datasource {} is initialized", datasourceId, e);
			return true;
		}
	}

}
