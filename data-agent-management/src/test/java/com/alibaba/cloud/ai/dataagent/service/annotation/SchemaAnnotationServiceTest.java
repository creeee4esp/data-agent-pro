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

import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotation;
import com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceMapper;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceTablesMapper;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaInitJobService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 审核和生效（schema annotation spec 6、7） */
class SchemaAnnotationServiceTest {

	private static final int DS = 3;

	private AnnotationPipelineTest.FakeAnnotationMapper mapper;

	private SchemaInitJobService jobService;

	private SchemaAnnotationService service;

	@BeforeEach
	void setUp() {
		mapper = new AnnotationPipelineTest.FakeAnnotationMapper();
		jobService = mock(SchemaInitJobService.class);
		AgentDatasourceMapper agentDatasourceMapper = mock(AgentDatasourceMapper.class);
		when(agentDatasourceMapper.selectAnyAgentIdByDatasourceId(DS)).thenReturn(1L);
		AgentDatasourceTablesMapper tablesMapper = mock(AgentDatasourceTablesMapper.class);
		when(tablesMapper.getSelectedTablesByDatasourceId(DS)).thenReturn(List.of("orders"));
		service = new SchemaAnnotationService(mapper, jobService, agentDatasourceMapper, tablesMapper);
	}

	private SchemaAnnotation add(String table, String column, String confidence, String status) {
		SchemaAnnotation row = SchemaAnnotation.builder()
			.datasourceId(DS)
			.scope(column.isEmpty() ? SchemaAnnotation.SCOPE_TABLE : SchemaAnnotation.SCOPE_COLUMN)
			.tableName(table)
			.columnName(column)
			.source(SchemaAnnotation.SOURCE_LLM)
			.description(table + "." + column)
			.confidence(confidence)
			.status(status)
			.structureHash("h")
			.createTime(LocalDateTime.now())
			.updateTime(LocalDateTime.now())
			.build();
		mapper.insert(row);
		return row;
	}

	@Test
	void tablesAreSortedByWhatNeedsReviewMost() {
		add("a", "x", "HIGH", SchemaAnnotation.STATUS_PENDING);
		add("b", "x", "LOW", SchemaAnnotation.STATUS_PENDING);
		add("b", "y", "LOW", SchemaAnnotation.STATUS_ACCEPTED);
		add("c", "x", "MEDIUM", SchemaAnnotation.STATUS_REJECTED);

		SchemaAnnotationService.Page<SchemaAnnotationService.TableSummary> page = service.tables(DS, null, null, null,
				1, 10);

		assertThat(page.items()).extracting(SchemaAnnotationService.TableSummary::tableName)
			.containsExactly("b", "a", "c");
		assertThat(page.items().get(0).low()).isEqualTo(2);
		assertThat(page.items().get(0).accepted()).isEqualTo(1);
		assertThat(service.tables(DS, null, "MEDIUM", null, 1, 10).total()).isEqualTo(1);
		assertThat(service.tables(DS, null, null, "A", 1, 10).items()).hasSize(1);
		assertThat(service.tables(DS, null, null, null, 2, 2).items()).extracting(s -> s.tableName())
			.containsExactly("c");
	}

	@Test
	void editMakesItManualAndRequestsASync() {
		SchemaAnnotation row = add("orders", "amt", "LOW", SchemaAnnotation.STATUS_PENDING);

		SchemaAnnotation edited = service.update(DS, row.getId(), SchemaAnnotationService.EDIT, " 实付金额 ",
				"支付金额，付款 ,支付金额");

		assertThat(edited.getSource()).isEqualTo(SchemaAnnotation.SOURCE_MANUAL);
		assertThat(edited.getStatus()).isEqualTo(SchemaAnnotation.STATUS_ACCEPTED);
		assertThat(edited.getDescription()).isEqualTo("实付金额");
		assertThat(edited.getSynonyms()).isEqualTo("支付金额,付款");
		assertThat(edited.getConfidence()).isNull();
		verify(jobService).submit(1L, DS, List.of("orders"), SchemaInitJobStatus.Trigger.ANNOTATION,
				SchemaInitJobStatus.Mode.INCREMENTAL);
	}

	@Test
	void staleAnnotationsCannotBeAcceptedButCanBeEdited() {
		SchemaAnnotation row = add("orders", "amt", "HIGH", SchemaAnnotation.STATUS_STALE);

		assertThatThrownBy(() -> service.update(DS, row.getId(), SchemaAnnotationService.ACCEPT, null, null))
			.hasMessageContaining("过期");
		SchemaAnnotation edited = service.update(DS, row.getId(), SchemaAnnotationService.EDIT, "新描述", null);
		assertThat(edited.getStructureHash()).isEmpty();
		assertThat(edited.getStatus()).isEqualTo(SchemaAnnotation.STATUS_ACCEPTED);
	}

	@Test
	void otherDatasourcesAndUnknownActionsAreRejected() {
		SchemaAnnotation row = add("orders", "amt", "HIGH", SchemaAnnotation.STATUS_PENDING);
		assertThatThrownBy(() -> service.update(4, row.getId(), SchemaAnnotationService.ACCEPT, null, null))
			.hasMessageContaining("不存在");
		assertThatThrownBy(() -> service.update(DS, row.getId(), "DELETE", null, null))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> service.update(DS, row.getId(), SchemaAnnotationService.EDIT, " ", null))
			.hasMessageContaining("不能为空");
	}

	@Test
	void batchOnlyTouchesPendingRowsAndSyncsOnce() {
		add("orders", "a", "HIGH", SchemaAnnotation.STATUS_PENDING);
		add("orders", "b", "LOW", SchemaAnnotation.STATUS_PENDING);
		add("orders", "c", "HIGH", SchemaAnnotation.STATUS_REJECTED);
		add("users", "d", "HIGH", SchemaAnnotation.STATUS_PENDING);

		assertThat(service.batch(DS, "orders", "HIGH", SchemaAnnotationService.ACCEPT)).isEqualTo(1);
		assertThat(service.batch(DS, null, null, SchemaAnnotationService.REJECT)).isEqualTo(2);
		assertThat(service.batch(DS, null, null, SchemaAnnotationService.REJECT)).isZero();
		verify(jobService, times(2)).submit(any(), any(), any(), any(), any());
		assertThat(mapper.rows).extracting(SchemaAnnotation::getStatus)
			.containsExactly("ACCEPTED", "REJECTED", "REJECTED", "REJECTED");
	}

	@Test
	void databaseSummaryCanBeEditedAndExportIsCsv() {
		AnnotationOutput.DatabaseResult value = new AnnotationOutput.DatabaseResult();
		value.setDomain("零售");
		SchemaAnnotation saved = service.updateDatabase(DS, value);
		assertThat(saved.getSource()).isEqualTo(SchemaAnnotation.SOURCE_MANUAL);
		assertThat(saved.getDescription()).contains("\"domain\":\"零售\"");
		verify(jobService, never()).submit(any(), any(), any(), any(), any());

		SchemaAnnotation row = add("orders", "amt", "HIGH", SchemaAnnotation.STATUS_PENDING);
		row.setEvidence("[\"名字\",\"样本\"]");
		row.setDescription("金额，含\"税\"");
		mapper.updateContent(row);
		String csv = service.exportCsv(DS);
		assertThat(csv).startsWith("\uFEFF表,列")
			.contains("\"orders\",\"amt\",,\"金额，含\"\"税\"\"\"")
			.contains("\"名字；样本\"")
			.doesNotContain("零售");
	}

	@Test
	void overlayPriority() {
		ColumnInfoBO column = ColumnInfoBO.builder().name("amt").type("DECIMAL").build();
		String hash = AnnotationRules.columnHash("orders", column);
		List<Long> stale = new ArrayList<>();
		Map<Long, String> rehash = new java.util.HashMap<>();
		SchemaAnnotation accepted = SchemaAnnotation.builder()
			.id(1L)
			.source(SchemaAnnotation.SOURCE_LLM)
			.description("金额")
			.status(SchemaAnnotation.STATUS_ACCEPTED)
			.confidence("HIGH")
			.structureHash(hash)
			.build();

		assertThat(AnnotationOverlay.effective(accepted, "amt", null, hash, stale, rehash)).isEqualTo("金额");
		// 数据库里有像样的原注释：原注释优先
		assertThat(AnnotationOverlay.effective(accepted, "amt", "实付金额", hash, stale, rehash)).isNull();
		// 人工编辑优先于原注释
		SchemaAnnotation manual = accepted.toBuilder().source(SchemaAnnotation.SOURCE_MANUAL).synonyms("付款,实付").build();
		assertThat(AnnotationOverlay.effective(manual, "amt", "实付金额", hash, stale, rehash)).isEqualTo("金额；又称：付款、实付");
		// 待审核的不生效；低置信度带推测标记
		assertThat(AnnotationOverlay.effective(accepted.toBuilder().status("PENDING").build(), "amt", null, hash, stale,
				rehash))
			.isNull();
		assertThat(AnnotationOverlay.effective(accepted.toBuilder().confidence("LOW").build(), "amt", null, hash, stale,
				rehash))
			.isEqualTo("金额（推测）");
		// 结构变了：过期
		assertThat(AnnotationOverlay.effective(accepted, "amt", null, "other", stale, rehash)).isNull();
		assertThat(stale).containsExactly(1L);
		// 人工修改过的过期注释：记下当前哈希后生效
		SchemaAnnotation reEdited = manual.toBuilder().id(2L).structureHash("").build();
		assertThat(AnnotationOverlay.effective(reEdited, "amt", null, "now", stale, rehash)).startsWith("金额");
		assertThat(rehash).containsEntry(2L, "now");
		assertThat(TableInfoBO.builder().name("t").build().getColumns()).isNull();
	}

}
