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
package com.alibaba.cloud.ai.dataagent.service.schema;

import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ResultSetBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.connector.DbQueryParameter;
import com.alibaba.cloud.ai.dataagent.connector.accessor.Accessor;
import com.alibaba.cloud.ai.dataagent.connector.accessor.AccessorFactory;
import com.alibaba.cloud.ai.dataagent.constant.Constant;
import com.alibaba.cloud.ai.dataagent.dto.ModelConfigDTO;
import com.alibaba.cloud.ai.dataagent.dto.datasource.SchemaInitRequest;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotation;
import com.alibaba.cloud.ai.dataagent.entity.SchemaDocSnapshot;
import com.alibaba.cloud.ai.dataagent.enums.ModelType;
import com.alibaba.cloud.ai.dataagent.mapper.SchemaAnnotationMapper;
import com.alibaba.cloud.ai.dataagent.mapper.SchemaDocSnapshotMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.ModelConfigDataService;
import com.alibaba.cloud.ai.dataagent.service.annotation.AnnotationOverlay;
import com.alibaba.cloud.ai.dataagent.service.vector.MetadataDocumentRetriever;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreService;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreServiceImpl;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.DynamicFilterService;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.MetadataAwareSimpleVectorStore;
import com.alibaba.cloud.ai.dataagent.support.KeywordEmbeddingModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 增量同步的端到端测试：真实的内存向量库和文档生成，数据库结构和快照表用内存替身。
 */
class SchemaSyncServiceTest {

	private static final int DS = 7;

	/** 当前"数据库"里的表：表名 → (表注释, 列) */
	private final Map<String, FakeTable> database = new LinkedHashMap<>();

	private final FakeSnapshotMapper snapshotMapper = new FakeSnapshotMapper();

	private CountingEmbeddingModel embeddingModel;

	private MetadataAwareSimpleVectorStore vectorStore;

	private ModelConfigDataService modelConfigDataService;

	private SchemaSyncService service;

	private SchemaInitRequest request;

	private SchemaAnnotationMapper annotationMapper;

	private final List<SchemaAnnotation> annotations = new ArrayList<>();

	@BeforeEach
	void setUp() throws Exception {
		embeddingModel = new CountingEmbeddingModel();
		vectorStore = new MetadataAwareSimpleVectorStore(embeddingModel);
		DataAgentProperties properties = new DataAgentProperties();
		properties.getVectorStore().setWriteBatchSize(3);
		AgentVectorStoreService vectorStoreService = new AgentVectorStoreServiceImpl(vectorStore,
				java.util.Optional.empty(), properties, new DynamicFilterService(null, null),
				new MetadataDocumentRetriever(new StandardEnvironment()));

		Accessor accessor = mock(Accessor.class);
		AccessorFactory accessorFactory = mock(AccessorFactory.class);
		when(accessorFactory.getAccessorByDbConfig(any())).thenReturn(accessor);
		when(accessor.showForeignKeys(any(), any())).thenReturn(List.of());
		when(accessor.fetchTables(any(), any())).thenAnswer(invocation -> {
			List<String> wanted = invocation.<DbQueryParameter>getArgument(1).getTables();
			List<TableInfoBO> tables = new ArrayList<>();
			for (String name : wanted) {
				FakeTable table = database.get(name);
				if (table != null) {
					tables.add(TableInfoBO.builder().name(name).description(table.comment).build());
				}
			}
			return tables;
		});
		when(accessor.showColumnsOfTables(any(), any())).thenAnswer(invocation -> {
			Map<String, List<ColumnInfoBO>> result = new LinkedHashMap<>();
			for (String name : invocation.<DbQueryParameter>getArgument(1).getTables()) {
				List<ColumnInfoBO> columns = new ArrayList<>();
				for (FakeColumn column : database.get(name).columns) {
					columns.add(ColumnInfoBO.builder()
						.name(column.name)
						.type(column.type)
						.description(column.comment)
						.primary(column.primary)
						.build());
				}
				result.put(name, columns);
			}
			return result;
		});
		// 样本值：每次查询返回不同的值，验证样本值变化不触发更新
		AtomicLong sampleCounter = new AtomicLong();
		when(accessor.executeSqlAndReturnObject(any(), any())).thenAnswer(invocation -> {
			Map<String, String> row = new HashMap<>();
			row.put("id", String.valueOf(sampleCounter.incrementAndGet()));
			return ResultSetBO.builder().column(List.of("id")).data(List.of(row)).build();
		});

		modelConfigDataService = mock(ModelConfigDataService.class);
		useModel("qwen3-embedding:0.6b");

		annotationMapper = mock(SchemaAnnotationMapper.class);
		when(annotationMapper.selectByDatasource(DS)).thenAnswer(invocation -> annotations);
		service = new SchemaSyncService(mock(SchemaService.class), accessorFactory,
				new TableMetadataService(accessorFactory, new ObjectMapper()), vectorStoreService, snapshotMapper,
				modelConfigDataService, properties, mock(PlatformTransactionManager.class),
				new AnnotationOverlay(annotationMapper));

		database.put("orders", new FakeTable("订单表", new FakeColumn("id", "INT", "订单ID", true),
				new FakeColumn("amount", "DECIMAL", "金额", false)));
		database.put("users", new FakeTable("用户表", new FakeColumn("id", "INT", "用户ID", true),
				new FakeColumn("name", "VARCHAR", "姓名", false)));
		request = new SchemaInitRequest();
		request.setDbConfig(DbConfigBO.builder().schema("shop").dialectType("mysql").build());
		request.setTables(List.of("orders", "users"));
	}

	private void useModel(String modelName) {
		when(modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING))
			.thenReturn(ModelConfigDTO.builder().provider("openai").baseUrl("http://127.0.0.1:11434").modelName(modelName).build());
	}

	private SchemaSyncService.SyncResult sync() throws Exception {
		embeddingModel.embedded.clear();
		return service.incremental(DS, request, SchemaInitProgress.NONE);
	}

	private List<Document> storedDocuments() {
		return vectorStore.findByFilter(
				new FilterExpressionBuilder().eq(Constant.DATASOURCE_ID, String.valueOf(DS)).build(),
				Integer.MAX_VALUE);
	}

	private Document column(String table, String column) {
		return storedDocuments().stream()
			.filter(d -> column.equals(d.getMetadata().get("name")) && table.equals(d.getMetadata().get("tableName")))
			.findFirst()
			.orElseThrow();
	}

	@Test
	void firstSyncAddsEverythingAndASecondSyncDoesNothing() throws Exception {
		SchemaSyncService.SyncResult first = sync();

		assertThat(first).isEqualTo(new SchemaSyncService.SyncResult(6, 0, 0, 0));
		assertThat(storedDocuments()).hasSize(6);
		assertThat(snapshotMapper.rows).hasSize(6);
		assertThat(column("orders", "amount").getMetadata().get("samples")).isNotNull();

		SchemaSyncService.SyncResult second = sync();

		assertThat(second).isEqualTo(SchemaSyncService.SyncResult.NONE);
		assertThat(embeddingModel.embedded).isEmpty();
	}

	@Test
	void onlyChangedColumnsAreEmbedded() throws Exception {
		sync();
		String untouchedId = column("users", "name").getId();
		String oldSamples = String.valueOf(column("users", "name").getMetadata().get("samples"));

		database.get("orders").columns.add(new FakeColumn("status", "VARCHAR", "状态", false));
		database.get("orders").columns.get(1).comment = "实付金额";
		SchemaSyncService.SyncResult result = sync();

		assertThat(result).isEqualTo(new SchemaSyncService.SyncResult(1, 1, 0, 0));
		assertThat(embeddingModel.embedded).hasSize(2)
			.allMatch(text -> text.startsWith("status;") || text.startsWith("amount;"));
		assertThat(column("orders", "amount").getText()).contains("实付金额");
		assertThat(storedDocuments()).hasSize(7);
		// 没变的列：ID 和样本值都不动
		assertThat(column("users", "name").getId()).isEqualTo(untouchedId);
		assertThat(String.valueOf(column("users", "name").getMetadata().get("samples"))).isEqualTo(oldSamples);
	}

	@Test
	void tableCommentChangeReembedsTheTableAndAllItsColumns() throws Exception {
		sync();

		database.get("orders").comment = "销售订单";
		SchemaSyncService.SyncResult result = sync();

		assertThat(result).isEqualTo(new SchemaSyncService.SyncResult(0, 3, 0, 0));
		assertThat(storedDocuments()).hasSize(6);
	}

	@Test
	void metadataOnlyChangesAreMergedWithoutEmbedding() throws Exception {
		sync();
		String id = column("orders", "amount").getId();

		database.get("orders").columns.get(1).primary = true;
		SchemaSyncService.SyncResult result = sync();

		// 列的 primary 变了，表的 primaryKey 也变了
		assertThat(result).isEqualTo(new SchemaSyncService.SyncResult(0, 0, 2, 0));
		assertThat(embeddingModel.embedded).isEmpty();
		assertThat(column("orders", "amount").getId()).isEqualTo(id);
		assertThat(column("orders", "amount").getMetadata().get("primary")).isEqualTo(true);
		assertThat(sync()).isEqualTo(SchemaSyncService.SyncResult.NONE);
	}

	@Test
	void droppedOrDeselectedTablesAreDeleted() throws Exception {
		sync();

		database.remove("users");
		SchemaSyncService.SyncResult result = sync();

		assertThat(result).isEqualTo(new SchemaSyncService.SyncResult(0, 0, 0, 3));
		assertThat(storedDocuments()).hasSize(3)
			.allMatch(d -> "orders".equals(d.getMetadata().getOrDefault("tableName", d.getMetadata().get("name"))));
		assertThat(snapshotMapper.rows).hasSize(3);
	}

	@Test
	void noTablesReadRefusesToDeleteAnything() throws Exception {
		sync();
		database.clear();

		assertThatThrownBy(this::sync).hasMessage(SchemaSyncService.NO_TABLES_MESSAGE);
		assertThat(storedDocuments()).hasSize(6);
	}

	@Test
	void snapshotIsBootstrappedFromExistingDocumentsAndDuplicatesAreRemoved() throws Exception {
		sync();
		// 模拟以前全量初始化写入的文档：快照不存在，向量库里还有一个重复文档
		Document original = column("orders", "amount");
		vectorStore.add(List.of(Document.builder().text(original.getText()).metadata(original.getMetadata()).build()));
		snapshotMapper.rows.clear();
		assertThat(storedDocuments()).hasSize(7);

		SchemaSyncService.SyncResult result = sync();

		assertThat(result).isEqualTo(SchemaSyncService.SyncResult.NONE);
		assertThat(embeddingModel.embedded).isEmpty();
		assertThat(storedDocuments()).hasSize(6);
		assertThat(snapshotMapper.rows).hasSize(6);
	}

	@Test
	void changedEmbeddingModelIsRejected() throws Exception {
		sync();
		useModel("bge-m3");

		assertThatThrownBy(this::sync).hasMessage(SchemaSyncService.MODEL_CHANGED_MESSAGE);
	}

	@Test
	void retryAfterAFailedBatchLeavesNoDuplicates() throws Exception {
		embeddingModel.failAfter = 4;
		assertThatThrownBy(this::sync).hasMessageContaining("simulated");
		embeddingModel.failAfter = Integer.MAX_VALUE;

		SchemaSyncService.SyncResult result = sync();

		assertThat(storedDocuments()).hasSize(6);
		assertThat(snapshotMapper.rows).hasSize(6);
		assertThat(result.added()).isPositive().isLessThan(6);
		assertThat(sync()).isEqualTo(SchemaSyncService.SyncResult.NONE);
	}

	@Test
	void deleteAllRemovesVectorsAndSnapshot() throws Exception {
		sync();

		service.deleteAll(DS);

		assertThat(storedDocuments()).isEmpty();
		assertThat(snapshotMapper.rows).isEmpty();
	}

	@Test
	void acceptedAnnotationReplacesAMissingCommentAndGoesStaleWhenTheColumnChanges() throws Exception {
		database.get("orders").columns.get(1).comment = null;
		sync();
		ColumnInfoBO amount = ColumnInfoBO.builder().name("amount").type("DECIMAL").build();
		annotations.add(SchemaAnnotation.builder()
			.id(1L)
			.datasourceId(DS)
			.scope(SchemaAnnotation.SCOPE_COLUMN)
			.tableName("orders")
			.columnName("amount")
			.source(SchemaAnnotation.SOURCE_LLM)
			.description("实付金额（元）")
			.synonyms("支付金额")
			.confidence("LOW")
			.status(SchemaAnnotation.STATUS_ACCEPTED)
			.structureHash(
					com.alibaba.cloud.ai.dataagent.service.annotation.AnnotationRules.columnHash("orders", amount))
			.build());

		SchemaSyncService.SyncResult result = sync();

		assertThat(result.reembedded()).isEqualTo(1);
		Document doc = column("orders", "amount");
		assertThat(doc.getText()).contains("实付金额（元）（推测）；又称：支付金额");
		assertThat(doc.getMetadata()).containsEntry(AnnotationOverlay.DESCRIPTION_SOURCE, "LLM");
		assertThat(sync()).isEqualTo(SchemaSyncService.SyncResult.NONE);

		// 类型变了：注释过期，不再生效，回到没有注释
		database.get("orders").columns.set(1, new FakeColumn("amount", "BIGINT", null, false));
		sync();
		org.mockito.Mockito.verify(annotationMapper)
			.updateStatusByIds(org.mockito.ArgumentMatchers.eq(List.of(1L)),
					org.mockito.ArgumentMatchers.eq(SchemaAnnotation.STATUS_STALE), any());
		assertThat(column("orders", "amount").getText()).doesNotContain("实付金额");
	}

	@Test
	void documentIdsAreDeterministic() {
		SchemaDocDigest.Key key = SchemaDocDigest.Key.column("orders", "amount");
		assertThat(SchemaDocDigest.documentId(DS, key, "h")).isEqualTo(SchemaDocDigest.documentId(DS, key, "h"))
			.isNotEqualTo(SchemaDocDigest.documentId(DS, key, "h2"))
			.isNotEqualTo(SchemaDocDigest.documentId(8, key, "h"));
	}

	private static final class FakeTable {

		String comment;

		final List<FakeColumn> columns;

		FakeTable(String comment, FakeColumn... columns) {
			this.comment = comment;
			this.columns = new ArrayList<>(List.of(columns));
		}

	}

	private static final class FakeColumn {

		final String name;

		final String type;

		String comment;

		boolean primary;

		FakeColumn(String name, String type, String comment, boolean primary) {
			this.name = name;
			this.type = type;
			this.comment = comment;
			this.primary = primary;
		}

	}

	/** 记录嵌入了哪些文本；可以设置第几次之后失败 */
	private static final class CountingEmbeddingModel implements EmbeddingModel {

		private final KeywordEmbeddingModel delegate = new KeywordEmbeddingModel();

		final List<String> embedded = new ArrayList<>();

		int failAfter = Integer.MAX_VALUE;

		private int calls;

		@Override
		public EmbeddingResponse call(EmbeddingRequest request) {
			request.getInstructions().forEach(this::record);
			return delegate.call(request);
		}

		@Override
		public float[] embed(Document document) {
			record(document.getText());
			return delegate.embed(document);
		}

		@Override
		public float[] embed(String text) {
			record(text);
			return delegate.embed(text);
		}

		@Override
		public int dimensions() {
			return delegate.dimensions();
		}

		private void record(String text) {
			if (++calls > failAfter) {
				throw new IllegalStateException("simulated embedding outage");
			}
			embedded.add(text);
		}

	}

	/** 内存里的快照表 */
	private static final class FakeSnapshotMapper implements SchemaDocSnapshotMapper {

		final List<SchemaDocSnapshot> rows = new ArrayList<>();

		private long nextId = 1;

		@Override
		public List<SchemaDocSnapshot> selectByDatasource(Integer datasourceId) {
			return rows.stream().filter(r -> r.getDatasourceId().equals(datasourceId)).toList();
		}

		@Override
		public int countByDatasource(Integer datasourceId) {
			return selectByDatasource(datasourceId).size();
		}

		@Override
		public int insertBatch(List<SchemaDocSnapshot> batch) {
			for (SchemaDocSnapshot row : batch) {
				boolean duplicate = rows.stream()
					.anyMatch(r -> r.getDatasourceId().equals(row.getDatasourceId())
							&& r.getDocType().equals(row.getDocType()) && r.getTableName().equals(row.getTableName())
							&& r.getColumnName().equals(row.getColumnName()));
				if (duplicate) {
					throw new IllegalStateException("duplicate snapshot row " + row);
				}
				row.setId(nextId++);
				rows.add(row);
			}
			return batch.size();
		}

		@Override
		public int deleteByIds(List<Long> ids) {
			int before = rows.size();
			rows.removeIf(r -> ids.contains(r.getId()));
			return before - rows.size();
		}

		@Override
		public int deleteByDatasource(Integer datasourceId) {
			int before = rows.size();
			rows.removeIf(r -> r.getDatasourceId().equals(datasourceId));
			return before - rows.size();
		}

	}

}
