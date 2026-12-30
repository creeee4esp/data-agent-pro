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
package com.alibaba.cloud.ai.dataagent.service.annotation;

import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ResultSetBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.connector.DbQueryParameter;
import com.alibaba.cloud.ai.dataagent.connector.accessor.Accessor;
import com.alibaba.cloud.ai.dataagent.connector.accessor.AccessorFactory;
import com.alibaba.cloud.ai.dataagent.entity.BusinessKnowledge;
import com.alibaba.cloud.ai.dataagent.entity.Datasource;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotation;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotationJob;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceTablesMapper;
import com.alibaba.cloud.ai.dataagent.mapper.BusinessKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.mapper.SchemaAnnotationMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.datasource.DatasourceService;
import com.alibaba.cloud.ai.dataagent.service.schema.TableMetadataService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 生成流程：范围、家族继承、顺序、置信度、业务知识、人工编辑不覆盖、自动采用、跨表统一。模型用替身。
 */
class AnnotationPipelineTest {

	private static final int DS = 3;

	private final Map<String, TableInfoBO> database = new LinkedHashMap<>();

	private final FakeAnnotationMapper annotations = new FakeAnnotationMapper();

	private final List<String> generatedOrder = new CopyOnWriteArrayList<>();

	private final List<AnnotationGenerator.TableContext> contexts = new CopyOnWriteArrayList<>();

	private AnnotationGenerator generator;

	private BusinessKnowledgeMapper knowledgeMapper;

	private AnnotationPipeline pipeline;

	@BeforeEach
	void setUp() throws Exception {
		// dim_user 被 orders 引用；orders_202501 是 orders 的分表；c_x 列名看不懂
		database.put("dim_user",
				table("dim_user", "", col("user_id", "INT", null, true), col("user_nm", "VARCHAR", null, false)));
		database.put("orders",
				table("orders", "订单表", col("order_id", "INT", "订单ID", true), col("user_id", "INT", null, false),
						col("pay_amt", "DECIMAL", null, false), col("c_x", "VARCHAR", null, false)));
		database.put("orders_202501",
				table("orders_202501", "", col("order_id", "INT", "订单ID", true), col("user_id", "INT", null, false),
						col("pay_amt", "DECIMAL", null, false), col("c_x", "VARCHAR", null, false)));
		database.put("done", table("done", "已有注释", col("id", "INT", "主键", true)));

		DatasourceService datasourceService = mock(DatasourceService.class);
		when(datasourceService.getDatasourceById(DS)).thenReturn(new Datasource());
		when(datasourceService.getDbConfig(any()))
			.thenReturn(DbConfigBO.builder().schema("shop").dialectType("mysql").build());
		when(datasourceService.getLogicalRelations(DS)).thenReturn(List.of());
		Accessor accessor = mock(Accessor.class);
		AccessorFactory accessorFactory = mock(AccessorFactory.class);
		when(accessorFactory.getAccessorByDbConfig(any())).thenReturn(accessor);
		when(accessor.showForeignKeys(any(), any())).thenReturn(List.of());
		when(accessor.fetchTables(any(), any())).thenAnswer(invocation -> {
			List<TableInfoBO> result = new ArrayList<>();
			for (TableInfoBO t : database.values()) {
				result.add(TableInfoBO.builder().name(t.getName()).description(t.getDescription()).build());
			}
			return result;
		});
		when(accessor.showColumnsOfTables(any(), any())).thenAnswer(invocation -> {
			Map<String, List<ColumnInfoBO>> result = new LinkedHashMap<>();
			for (String name : invocation.<DbQueryParameter>getArgument(1).getTables()) {
				List<ColumnInfoBO> copy = new ArrayList<>();
				for (ColumnInfoBO c : database.get(name).getColumns()) {
					copy.add(ColumnInfoBO.builder()
						.name(c.getName())
						.type(c.getType())
						.description(c.getDescription())
						.primary(c.isPrimary())
						.build());
				}
				result.put(name, copy);
			}
			return result;
		});
		when(accessor.executeSqlAndReturnObject(any(), any())).thenAnswer(invocation -> {
			List<Map<String, String>> rows = new ArrayList<>();
			for (int i = 0; i < 30; i++) {
				Map<String, String> row = new HashMap<>();
				row.put("user_id", String.valueOf(i % 5));
				row.put("pay_amt", "12." + (i % 10) + "0");
				row.put("c_x", "v" + i);
				row.put("user_nm", "name" + i);
				rows.add(row);
			}
			return ResultSetBO.builder().data(rows).build();
		});
		AgentDatasourceTablesMapper tablesMapper = mock(AgentDatasourceTablesMapper.class);
		when(tablesMapper.getSelectedTablesByDatasourceId(DS)).thenAnswer(i -> new ArrayList<>(database.keySet()));
		knowledgeMapper = mock(BusinessKnowledgeMapper.class);
		when(knowledgeMapper.selectByDatasourceId(3L))
			.thenReturn(List.of(BusinessKnowledge.builder().businessTerm("支付金额").description("实付").isDeleted(0).build(),
					BusinessKnowledge.builder().businessTerm("已删除").isDeleted(1).build()));

		generator = mock(AnnotationGenerator.class);
		when(generator.inferDatabase(any(), any(), any())).thenReturn(databaseResult());
		when(generator.generate(any())).thenAnswer(invocation -> {
			AnnotationGenerator.TableContext context = invocation.getArgument(0);
			generatedOrder.add(context.table().getName());
			contexts.add(context);
			AnnotationOutput.TableResult result = new AnnotationOutput.TableResult();
			AnnotationOutput.TablePart part = new AnnotationOutput.TablePart();
			part.setDescription(context.table().getName() + " 表");
			result.setTable(part);
			for (ColumnInfoBO column : context.table().getColumns()) {
				AnnotationOutput.ColumnPart c = new AnnotationOutput.ColumnPart();
				c.setName(column.getName());
				c.setDescription(context.table().getName() + "." + column.getName());
				c.setRole(column.getName().endsWith("amt") ? "MEASURE" : "ATTRIBUTE");
				c.setEvidence(column.getName().equals("pay_amt") ? List.of("业务知识：支付金额") : List.of("名字"));
				result.getColumns().add(c);
			}
			return result;
		});

		DataAgentProperties properties = new DataAgentProperties();
		properties.getAnnotation().setConcurrency(1);
		pipeline = new AnnotationPipeline(datasourceService, accessorFactory,
				new TableMetadataService(accessorFactory, new ObjectMapper()), tablesMapper, knowledgeMapper,
				annotations, generator, properties);
	}

	private static AnnotationOutput.DatabaseResult databaseResult() {
		AnnotationOutput.DatabaseResult result = new AnnotationOutput.DatabaseResult();
		result.setDomain("电商");
		return result;
	}

	private static TableInfoBO table(String name, String comment, ColumnInfoBO... columns) {
		return TableInfoBO.builder().name(name).description(comment).columns(new ArrayList<>(List.of(columns))).build();
	}

	private static ColumnInfoBO col(String name, String type, String comment, boolean primary) {
		return ColumnInfoBO.builder().name(name).type(type).description(comment).primary(primary).build();
	}

	private SchemaAnnotationJob job(String scope, boolean autoAccept) {
		return SchemaAnnotationJob.builder()
			.id(9L)
			.datasourceId(DS)
			.scope(scope)
			.hideComments(false)
			.autoAcceptHigh(autoAccept)
			.model("openai|x|qwen")
			.build();
	}

	private SchemaAnnotation find(String table, String column) {
		return annotations.rows.stream()
			.filter(r -> r.getTableName().equals(table) && r.getColumnName().equals(column))
			.findFirst()
			.orElse(null);
	}

	@Test
	void missingScopeOnlyFillsGapsAndShardsInherit() throws Exception {
		AnnotationPipeline.Progress progress = new AnnotationPipeline.Progress();
		pipeline.run(job(SchemaAnnotationJob.SCOPE_MISSING, false), progress);

		// 分表继承 orders，不单独调用；done 没有缺失，不调用
		assertThat(generatedOrder).containsExactlyInAnyOrder("dim_user", "orders");
		assertThat(generatedOrder.get(0)).isEqualTo("dim_user");
		assertThat(progress.tableTotal.get()).isEqualTo(2);
		// 原注释完整的不写
		assertThat(find("orders", "order_id")).isNull();
		assertThat(find("orders", "")).isNull();
		assertThat(find("done", "")).isNull();
		assertThat(find("orders", "pay_amt").getDescription()).isEqualTo("orders.pay_amt");
		SchemaAnnotation inherited = find("orders_202501", "pay_amt");
		assertThat(inherited.getEvidence()).contains("继承自 orders");
		assertThat(find("orders_202501", "").getDescription()).isEqualTo("orders 表");
		assertThat(find("", "").getScope()).isEqualTo(SchemaAnnotation.SCOPE_DATABASE);
		assertThat(annotations.rows).allMatch(r -> r.getJobId() == 9L && "openai|x|qwen".equals(r.getModel()));
		assertThat(annotations.rows).filteredOn(r -> !SchemaAnnotation.SCOPE_DATABASE.equals(r.getScope()))
			.allMatch(r -> SchemaAnnotation.STATUS_PENDING.equals(r.getStatus()));
	}

	@Test
	void confidenceAndKnowledgeEvidence() throws Exception {
		pipeline.run(job(SchemaAnnotationJob.SCOPE_MISSING, true), new AnnotationPipeline.Progress());

		// pay_amt：名字看得懂 + 数值且是度量 + 业务知识 → 高，并且自动采用
		SchemaAnnotation payAmt = find("orders", "pay_amt");
		assertThat(payAmt.getConfidence()).isEqualTo("HIGH");
		assertThat(payAmt.getStatus()).isEqualTo(SchemaAnnotation.STATUS_ACCEPTED);
		// c_x：名字看不懂、样本没有规律 → 低，不自动采用
		SchemaAnnotation cx = find("orders", "c_x");
		assertThat(cx.getConfidence()).isEqualTo("LOW");
		assertThat(cx.getStatus()).isEqualTo(SchemaAnnotation.STATUS_PENDING);
		AnnotationGenerator.TableContext orders = contexts.stream()
			.filter(c -> c.table().getName().equals("orders"))
			.findFirst()
			.orElseThrow();
		assertThat(orders.knowledge()).extracting(m -> m.knowledge().getBusinessTerm()).containsExactly("支付金额");
		assertThat(orders.database()).isEqualTo("业务领域：电商");
		assertThat(orders.profiles().get("pay_amt").sampledRows()).isEqualTo(30);
	}

	@Test
	void manualEditsAreNotOverwritten() throws Exception {
		annotations.insert(SchemaAnnotation.builder()
			.datasourceId(DS)
			.scope(SchemaAnnotation.SCOPE_COLUMN)
			.tableName("orders")
			.columnName("pay_amt")
			.source(SchemaAnnotation.SOURCE_MANUAL)
			.description("人工写的")
			.status(SchemaAnnotation.STATUS_ACCEPTED)
			.structureHash("h")
			.createTime(LocalDateTime.now())
			.updateTime(LocalDateTime.now())
			.build());

		pipeline.run(job(SchemaAnnotationJob.SCOPE_ALL, false), new AnnotationPipeline.Progress());

		assertThat(find("orders", "pay_amt").getDescription()).isEqualTo("人工写的");
		// ALL 范围：原注释完整的也生成
		assertThat(find("orders", "order_id")).isNotNull();
		assertThat(find("done", "id")).isNotNull();
	}

	@Test
	void sameNameColumnsAreUnified() throws Exception {
		// dim_user.user_id 是主键（关联 + 名字 → 高），orders.user_id 取值重合，统一成 dim_user 的描述
		pipeline.run(job(SchemaAnnotationJob.SCOPE_MISSING, false), new AnnotationPipeline.Progress());

		assertThat(find("orders", "user_id").getDescription()).isEqualTo("dim_user.user_id");
		assertThat(find("orders", "user_id").getEvidence()).contains("与 dim_user.user_id 统一");
	}

	@Test
	void tablesScopeAndFailuresAreRecorded() throws Exception {
		org.mockito.Mockito.doThrow(new IllegalStateException("模型输出的列和输入的列对不上")).when(generator).generate(any());
		SchemaAnnotationJob job = job(SchemaAnnotationJob.SCOPE_TABLES, false);
		job.setTables("[\"dim_user\",\"missing_table\"]");
		AnnotationPipeline.Progress progress = new AnnotationPipeline.Progress();

		pipeline.run(job, progress);

		assertThat(progress.tableTotal.get()).isEqualTo(1);
		assertThat(progress.tablesFailed.get()).isEqualTo(1);
		assertThat(progress.failures).containsEntry("dim_user", "模型输出的列和输入的列对不上");
	}

	@Test
	void manualDatabaseSummaryIsReused() throws Exception {
		annotations.insert(SchemaAnnotation.builder()
			.datasourceId(DS)
			.scope(SchemaAnnotation.SCOPE_DATABASE)
			.tableName("")
			.columnName("")
			.source(SchemaAnnotation.SOURCE_MANUAL)
			.description("{\"domain\":\"人工写的领域\"}")
			.status(SchemaAnnotation.STATUS_ACCEPTED)
			.structureHash("")
			.createTime(LocalDateTime.now())
			.updateTime(LocalDateTime.now())
			.build());

		pipeline.run(job(SchemaAnnotationJob.SCOPE_MISSING, false), new AnnotationPipeline.Progress());

		verify(generator, never()).inferDatabase(any(), any(), any());
		assertThat(contexts.get(0).database()).isEqualTo("业务领域：人工写的领域");
	}

	/** 内存里的注释表 */
	static final class FakeAnnotationMapper implements SchemaAnnotationMapper {

		final List<SchemaAnnotation> rows = new CopyOnWriteArrayList<>();

		private long nextId = 1;

		@Override
		public List<SchemaAnnotation> selectByDatasource(Integer datasourceId) {
			return rows.stream()
				.filter(r -> r.getDatasourceId().equals(datasourceId))
				.map(r -> r.toBuilder().build())
				.toList();
		}

		@Override
		public List<SchemaAnnotation> selectByTable(Integer datasourceId, String tableName) {
			return selectByDatasource(datasourceId).stream().filter(r -> r.getTableName().equals(tableName)).toList();
		}

		@Override
		public SchemaAnnotation selectById(Long id) {
			return rows.stream()
				.filter(r -> r.getId().equals(id))
				.map(r -> r.toBuilder().build())
				.findFirst()
				.orElse(null);
		}

		@Override
		public SchemaAnnotation selectOne(Integer datasourceId, String scope, String tableName, String columnName) {
			return selectByDatasource(datasourceId).stream()
				.filter(r -> r.getScope().equals(scope) && r.getTableName().equals(tableName)
						&& r.getColumnName().equals(columnName))
				.findFirst()
				.orElse(null);
		}

		@Override
		public synchronized int insert(SchemaAnnotation annotation) {
			if (selectOne(annotation.getDatasourceId(), annotation.getScope(), annotation.getTableName(),
					annotation.getColumnName()) != null) {
				throw new org.springframework.dao.DuplicateKeyException("uk_schema_annotation");
			}
			annotation.setId(nextId++);
			rows.add(annotation.toBuilder().build());
			return 1;
		}

		@Override
		public int updateContent(SchemaAnnotation annotation) {
			rows.replaceAll(r -> r.getId().equals(annotation.getId())
					? annotation.toBuilder().createTime(r.getCreateTime()).build() : r);
			return 1;
		}

		@Override
		public int updateStatus(Long id, String status, LocalDateTime now) {
			rows.replaceAll(r -> r.getId().equals(id) ? r.toBuilder().status(status).build() : r);
			return 1;
		}

		@Override
		public int updateStructureHash(Long id, String hash) {
			rows.replaceAll(r -> r.getId().equals(id) ? r.toBuilder().structureHash(hash).build() : r);
			return 1;
		}

		@Override
		public int updateStatusByIds(List<Long> ids, String status, LocalDateTime now) {
			rows.replaceAll(r -> ids.contains(r.getId()) ? r.toBuilder().status(status).build() : r);
			return ids.size();
		}

	}

}
