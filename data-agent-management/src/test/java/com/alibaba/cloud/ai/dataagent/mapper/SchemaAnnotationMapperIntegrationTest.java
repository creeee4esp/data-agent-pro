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
package com.alibaba.cloud.ai.dataagent.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import java.util.List;

import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotation;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotationJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

@MybatisTest
class SchemaAnnotationMapperIntegrationTest {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private SchemaAnnotationMapper mapper;

	@Autowired
	private SchemaAnnotationJobMapper jobMapper;

	private final LocalDateTime now = LocalDateTime.of(2026, 12, 30, 10, 0);

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("DROP TABLE IF EXISTS schema_annotation");
		jdbcTemplate.execute("DROP TABLE IF EXISTS schema_annotation_job");
		// 与 schema-h2.sql 相同，去掉了指向 datasource 的外键
		jdbcTemplate.execute("""
				CREATE TABLE schema_annotation (
				  id BIGINT NOT NULL AUTO_INCREMENT,
				  datasource_id INT NOT NULL,
				  scope VARCHAR(16) NOT NULL,
				  table_name VARCHAR(255) NOT NULL DEFAULT '',
				  column_name VARCHAR(255) NOT NULL DEFAULT '',
				  source VARCHAR(16) NOT NULL,
				  description TEXT NOT NULL,
				  synonyms VARCHAR(500) DEFAULT NULL,
				  role VARCHAR(16) DEFAULT NULL,
				  grain VARCHAR(255) DEFAULT NULL,
				  confidence VARCHAR(8) DEFAULT NULL,
				  evidence TEXT DEFAULT NULL,
				  status VARCHAR(16) NOT NULL,
				  original_comment VARCHAR(1000) DEFAULT NULL,
				  structure_hash CHAR(64) NOT NULL,
				  model VARCHAR(512) DEFAULT NULL,
				  job_id BIGINT DEFAULT NULL,
				  create_time TIMESTAMP(3) NOT NULL,
				  update_time TIMESTAMP(3) NOT NULL,
				  PRIMARY KEY (id),
				  CONSTRAINT uk_schema_annotation UNIQUE (datasource_id, scope, table_name, column_name)
				)
				""");
		jdbcTemplate.execute("""
				CREATE TABLE schema_annotation_job (
				  id BIGINT NOT NULL AUTO_INCREMENT,
				  datasource_id INT NOT NULL,
				  scope VARCHAR(16) NOT NULL,
				  tables TEXT DEFAULT NULL,
				  hide_comments TINYINT NOT NULL DEFAULT 0,
				  auto_accept_high TINYINT NOT NULL DEFAULT 0,
				  model VARCHAR(512) DEFAULT NULL,
				  status VARCHAR(16) NOT NULL,
				  phase VARCHAR(16) DEFAULT NULL,
				  table_total INT NOT NULL DEFAULT 0,
				  table_done INT NOT NULL DEFAULT 0,
				  tables_failed INT NOT NULL DEFAULT 0,
				  annotations_written INT NOT NULL DEFAULT 0,
				  error_msg VARCHAR(1000) DEFAULT NULL,
				  error_detail TEXT DEFAULT NULL,
				  active_key INT DEFAULT NULL,
				  create_time TIMESTAMP(3) NOT NULL,
				  start_time TIMESTAMP(3) DEFAULT NULL,
				  heartbeat_time TIMESTAMP(3) NOT NULL,
				  finish_time TIMESTAMP(3) DEFAULT NULL,
				  PRIMARY KEY (id),
				  CONSTRAINT uk_schema_annotation_job_active UNIQUE (active_key)
				)
				""");
	}

	private SchemaAnnotation row(String table, String column) {
		return SchemaAnnotation.builder()
			.datasourceId(3)
			.scope(column.isEmpty() ? SchemaAnnotation.SCOPE_TABLE : SchemaAnnotation.SCOPE_COLUMN)
			.tableName(table)
			.columnName(column)
			.source(SchemaAnnotation.SOURCE_LLM)
			.description("金额")
			.confidence("HIGH")
			.evidence("[\"名字\"]")
			.status(SchemaAnnotation.STATUS_PENDING)
			.structureHash("h".repeat(64))
			.createTime(now)
			.updateTime(now)
			.build();
	}

	@Test
	void annotationsAreUniquePerTargetAndCanBeUpdated() {
		SchemaAnnotation first = row("orders", "amt");
		mapper.insert(first);
		mapper.insert(row("orders", ""));
		assertThat(first.getId()).isNotNull();
		assertThatThrownBy(() -> mapper.insert(row("orders", "amt"))).isInstanceOf(DuplicateKeyException.class);

		assertThat(mapper.selectByTable(3, "orders")).hasSize(2);
		assertThat(mapper.selectOne(3, SchemaAnnotation.SCOPE_COLUMN, "orders", "amt").getEvidence())
			.isEqualTo("[\"名字\"]");

		SchemaAnnotation edited = first.toBuilder()
			.source(SchemaAnnotation.SOURCE_MANUAL)
			.description("实付金额")
			.status(SchemaAnnotation.STATUS_ACCEPTED)
			.updateTime(now.plusMinutes(1))
			.build();
		mapper.updateContent(edited);
		mapper.updateStructureHash(first.getId(), "");
		SchemaAnnotation stored = mapper.selectById(first.getId());
		assertThat(stored.getDescription()).isEqualTo("实付金额");
		assertThat(stored.getSource()).isEqualTo("MANUAL");
		assertThat(stored.getStructureHash().strip()).isEmpty();

		mapper.updateStatusByIds(List.of(first.getId()), SchemaAnnotation.STATUS_STALE, now);
		assertThat(mapper.selectById(first.getId()).getStatus()).isEqualTo("STALE");
	}

	@Test
	void onlyOneUnfinishedJobPerDatasource() {
		SchemaAnnotationJob job = SchemaAnnotationJob.builder()
			.datasourceId(3)
			.scope("MISSING")
			.hideComments(true)
			.autoAcceptHigh(false)
			.model("m")
			.createTime(now)
			.build();
		jobMapper.insert(job);
		assertThatThrownBy(() -> jobMapper.insert(SchemaAnnotationJob.builder()
			.datasourceId(3)
			.scope("ALL")
			.hideComments(false)
			.autoAcceptHigh(false)
			.createTime(now)
			.build())).isInstanceOf(DuplicateKeyException.class);

		assertThat(jobMapper.markRunning(job.getId(), now)).isEqualTo(1);
		assertThat(jobMapper.updateProgress(job.getId(), "GENERATING", 10, 4, 1, 20, now.plusSeconds(5))).isEqualTo(1);
		SchemaAnnotationJob running = jobMapper.selectActive(3);
		assertThat(running.getHideComments()).isTrue();
		assertThat(running.getTableDone()).isEqualTo(4);
		assertThat(running.getAnnotationsWritten()).isEqualTo(20);

		assertThat(jobMapper.failStale(now.plusSeconds(1), "interrupted", now.plusMinutes(1))).isZero();
		assertThat(jobMapper.finish(job.getId(), "SUCCEEDED", null, "{\"t\":\"x\"}", now.plusMinutes(2))).isEqualTo(1);
		assertThat(jobMapper.selectActive(3)).isNull();
		assertThat(jobMapper.selectLatest(3).getErrorDetail()).isEqualTo("{\"t\":\"x\"}");
	}

}
