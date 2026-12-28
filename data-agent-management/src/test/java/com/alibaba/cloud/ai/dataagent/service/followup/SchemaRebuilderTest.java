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
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.entity.AgentDatasource;
import com.alibaba.cloud.ai.dataagent.entity.LogicalRelation;
import com.alibaba.cloud.ai.dataagent.service.datasource.AgentDatasourceService;
import com.alibaba.cloud.ai.dataagent.service.datasource.DatasourceService;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaService;
import com.alibaba.cloud.ai.dataagent.service.semantic.SemanticModelService;
import com.alibaba.cloud.ai.dataagent.util.DatabaseUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SchemaRebuilderTest {

	private static final List<String> TABLES = List.of("trade_order", "pay_refund");

	private SchemaService schemaService;

	private AgentDatasourceService agentDatasourceService;

	private DatasourceService datasourceService;

	private SemanticModelService semanticModelService;

	private DatabaseUtil databaseUtil;

	private SchemaRebuilder rebuilder;

	@BeforeEach
	void setUp() {
		schemaService = mock(SchemaService.class);
		agentDatasourceService = mock(AgentDatasourceService.class);
		datasourceService = mock(DatasourceService.class);
		semanticModelService = mock(SemanticModelService.class);
		databaseUtil = mock(DatabaseUtil.class);
		rebuilder = new SchemaRebuilder(schemaService, agentDatasourceService, datasourceService, semanticModelService,
				databaseUtil);
		AgentDatasource datasource = new AgentDatasource();
		datasource.setDatasourceId(9);
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(datasource);
		DbConfigBO dbConfig = new DbConfigBO();
		dbConfig.setDialectType("mysql");
		when(databaseUtil.getAgentDbConfig(1L)).thenReturn(dbConfig);
	}

	private static Document table(String name) {
		return new Document(name, Map.of("name", name));
	}

	private static LogicalRelation relation(String source, String target) {
		LogicalRelation relation = new LogicalRelation();
		relation.setSourceTableName(source);
		relation.setSourceColumnName("order_id");
		relation.setTargetTableName(target);
		relation.setTargetColumnName("order_id");
		return relation;
	}

	@Test
	void rebuildsWithAllColumnsAndOnlyForeignKeysInsideTheTables() {
		Document column = new Document("c", Map.of("name", "pay_amount", "tableName", "trade_order"));
		Document fuzzyColumn = new Document("c2", Map.of("name", "province", "tableName", "pay_refund_bak"));
		List<Document> columns = List.of(column);
		Document tradeOrder = table("trade_order");
		Document payRefund = table("pay_refund");
		// 向量库按分词匹配，会连带返回名字相近的表和它们的列
		when(schemaService.getTableDocuments(9, TABLES))
			.thenReturn(List.of(tradeOrder, payRefund, table("pay_refund_bak")));
		when(schemaService.getColumnDocumentsByTableName(9, TABLES)).thenReturn(List.of(column, fuzzyColumn));
		doAnswer(invocation -> {
			SchemaDTO schema = invocation.getArgument(3);
			schema.setForeignKeys(List.of("pay_refund.order_id=trade_order.order_id"));
			return null;
		}).when(schemaService)
			.buildSchemaFromDocuments(eq("1"), eq(columns), eq(List.of(tradeOrder, payRefund)), any());
		when(datasourceService.getLogicalRelations(9)).thenReturn(List.of(relation("pay_refund", "trade_order"),
				relation("trade_order", "dim_region"), relation("trade_order", "pay_refund")));

		SchemaRebuilder.Rebuilt rebuilt = rebuilder.rebuild("1", TABLES);

		assertEquals("mysql", rebuilt.dialect());
		// 已有的不重复；有一端不在这几张表里的逻辑外键不带
		assertEquals(List.of("pay_refund.order_id=trade_order.order_id", "trade_order.order_id=pay_refund.order_id"),
				rebuilt.schema().getForeignKeys());
		verify(semanticModelService).getByAgentIdAndTableNames(1L, TABLES);
	}

	@Test
	void missingTable_returnsNull() {
		when(schemaService.getTableDocuments(9, TABLES)).thenReturn(List.of(table("trade_order")));

		assertNull(rebuilder.rebuild("1", TABLES));
		verify(schemaService, never()).getColumnDocumentsByTableName(any(), any());
	}

	@Test
	void noActiveDatasourceOrNoTables_returnsNull() {
		assertNull(rebuilder.rebuild("1", List.of()));
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(null);
		assertNull(rebuilder.rebuild("1", TABLES));
	}

}
