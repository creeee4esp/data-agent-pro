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
package com.alibaba.cloud.ai.dataagent.service.followup;

import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.entity.AgentDatasource;
import com.alibaba.cloud.ai.dataagent.entity.LogicalRelation;
import com.alibaba.cloud.ai.dataagent.prompt.PromptHelper;
import com.alibaba.cloud.ai.dataagent.service.datasource.AgentDatasourceService;
import com.alibaba.cloud.ai.dataagent.service.datasource.DatasourceService;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaService;
import com.alibaba.cloud.ai.dataagent.service.semantic.SemanticModelService;
import com.alibaba.cloud.ai.dataagent.util.DatabaseUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 按表名重新生成选表状态（spec 6.5），不调模型。和 TableRelationNode 里确定性的那部分一样：取这几张表当前的表文档和
 * <b>全部</b>列文档、拼上两端都在这几张表里的逻辑外键、生成语义模型提示和方言。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SchemaRebuilder {

	private final SchemaService schemaService;

	private final AgentDatasourceService agentDatasourceService;

	private final DatasourceService datasourceService;

	private final SemanticModelService semanticModelService;

	private final DatabaseUtil databaseUtil;

	/**
	 * 重新生成的结果，对应 TABLE_RELATION_OUTPUT、GENEGRATED_SEMANTIC_MODEL_PROMPT、DB_DIALECT_TYPE
	 */
	public record Rebuilt(SchemaDTO schema, String semanticModelPrompt, String dialect) {
	}

	/**
	 * @return 重新生成的结果；没有激活的数据源、或者有表已经取不到（表被删了、数据源换了）时返回 null
	 */
	public Rebuilt rebuild(String agentId, List<String> tableNames) {
		if (tableNames == null || tableNames.isEmpty()) {
			return null;
		}
		Long agent = Long.valueOf(agentId);
		AgentDatasource agentDatasource = agentDatasourceService.getCurrentAgentDatasource(agent);
		if (agentDatasource == null || agentDatasource.getDatasourceId() == null) {
			log.info("Cannot rebuild schema: no active datasource for agent {}", agentId);
			return null;
		}
		Integer datasourceId = agentDatasource.getDatasourceId();
		// 向量库的 IN 过滤按分词匹配：查 dim_region 会连带查出 dim_region_bak_xxx。这里只保留名字完全一致的
		Set<String> wanted = new HashSet<>(tableNames);
		List<Document> tableDocuments = schemaService.getTableDocuments(datasourceId, tableNames)
			.stream()
			.filter(document -> wanted.contains(metadata(document, DocumentMetadataConstant.NAME)))
			.toList();
		Set<String> found = new HashSet<>();
		tableDocuments.forEach(document -> found.add(metadata(document, DocumentMetadataConstant.NAME)));
		if (!found.containsAll(tableNames)) {
			log.info("Cannot rebuild schema: tables {} not all found (found {})", tableNames, found);
			return null;
		}
		List<Document> columnDocuments = schemaService.getColumnDocumentsByTableName(datasourceId, tableNames)
			.stream()
			.filter(document -> wanted.contains(metadata(document, DocumentMetadataConstant.TABLE_NAME)))
			.toList();

		DbConfigBO dbConfig = databaseUtil.getAgentDbConfig(agent);
		SchemaDTO schema = new SchemaDTO();
		schemaService.extractDatabaseName(schema, dbConfig);
		schemaService.buildSchemaFromDocuments(agentId, columnDocuments, tableDocuments, schema);
		List<String> logicalForeignKeys = logicalForeignKeys(datasourceId, found);
		if (!logicalForeignKeys.isEmpty()) {
			List<String> foreignKeys = new ArrayList<>(
					schema.getForeignKeys() == null ? List.of() : schema.getForeignKeys());
			logicalForeignKeys.stream().filter(fk -> !foreignKeys.contains(fk)).forEach(foreignKeys::add);
			schema.setForeignKeys(foreignKeys);
		}
		String semanticModelPrompt = PromptHelper
			.buildSemanticModelPrompt(semanticModelService.getByAgentIdAndTableNames(agent, tableNames));
		return new Rebuilt(schema, semanticModelPrompt, dbConfig.getDialectType());
	}

	private static String metadata(Document document, String key) {
		Object value = document.getMetadata().get(key);
		return value == null ? null : value.toString();
	}

	/** 两端都在这几张表里的逻辑外键，格式和 TableRelationNode 一致：a.x=b.y */
	private List<String> logicalForeignKeys(Integer datasourceId, Set<String> tables) {
		List<String> keys = new ArrayList<>();
		for (LogicalRelation relation : datasourceService.getLogicalRelations(datasourceId)) {
			if (tables.contains(relation.getSourceTableName()) && tables.contains(relation.getTargetTableName())) {
				String key = String.format("%s.%s=%s.%s", relation.getSourceTableName(), relation.getSourceColumnName(),
						relation.getTargetTableName(), relation.getTargetColumnName());
				if (!keys.contains(key)) {
					keys.add(key);
				}
			}
		}
		return keys;
	}

}
