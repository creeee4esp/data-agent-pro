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

import com.alibaba.cloud.ai.dataagent.entity.SchemaDocSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

@MybatisTest
class SchemaDocSnapshotMapperIntegrationTest {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private SchemaDocSnapshotMapper mapper;

	private final LocalDateTime now = LocalDateTime.of(2026, 12, 30, 10, 0);

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("DROP TABLE IF EXISTS schema_doc_snapshot");
		// 与 schema-h2.sql 相同，去掉了指向 datasource 的外键
		jdbcTemplate.execute("""
				CREATE TABLE schema_doc_snapshot (
				  id BIGINT NOT NULL AUTO_INCREMENT,
				  datasource_id INT NOT NULL,
				  doc_type VARCHAR(16) NOT NULL,
				  table_name VARCHAR(255) NOT NULL,
				  column_name VARCHAR(255) NOT NULL DEFAULT '',
				  doc_id VARCHAR(64) NOT NULL,
				  text_hash CHAR(64) NOT NULL,
				  meta_hash CHAR(64) NOT NULL,
				  embedding_model VARCHAR(512) NOT NULL,
				  update_time TIMESTAMP(3) NOT NULL,
				  PRIMARY KEY (id),
				  CONSTRAINT uk_schema_doc_snapshot UNIQUE (datasource_id, doc_type, table_name, column_name)
				)
				""");
	}

	private SchemaDocSnapshot row(int datasourceId, String type, String table, String column) {
		return SchemaDocSnapshot.builder()
			.datasourceId(datasourceId)
			.docType(type)
			.tableName(table)
			.columnName(column)
			.docId(table + "." + column)
			.textHash("t".repeat(64))
			.metaHash("m".repeat(64))
			.embeddingModel("openai|http://x|m|")
			.updateTime(now)
			.build();
	}

	@Test
	void insertSelectAndDelete() {
		mapper.insertBatch(List.of(row(1, "TABLE", "orders", ""), row(1, "COLUMN", "orders", "id"),
				row(1, "COLUMN", "Orders", "id"), row(2, "TABLE", "orders", "")));

		List<SchemaDocSnapshot> rows = mapper.selectByDatasource(1);
		assertThat(rows).hasSize(3).allMatch(r -> r.getId() != null && r.getUpdateTime().equals(now));
		assertThat(mapper.countByDatasource(2)).isEqualTo(1);

		Long first = rows.get(0).getId();
		assertThat(mapper.deleteByIds(List.of(first))).isEqualTo(1);
		assertThat(mapper.countByDatasource(1)).isEqualTo(2);
		assertThat(mapper.deleteByDatasource(1)).isEqualTo(2);
		assertThat(mapper.countByDatasource(2)).isEqualTo(1);
	}

	@Test
	void oneRowPerDocument() {
		mapper.insertBatch(List.of(row(1, "COLUMN", "orders", "id")));

		assertThatThrownBy(() -> mapper.insertBatch(List.of(row(1, "COLUMN", "orders", "id"))))
			.isInstanceOf(DuplicateKeyException.class);
	}

}
