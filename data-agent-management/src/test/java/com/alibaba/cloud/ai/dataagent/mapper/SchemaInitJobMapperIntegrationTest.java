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

import com.alibaba.cloud.ai.dataagent.entity.SchemaInitJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

@MybatisTest
class SchemaInitJobMapperIntegrationTest {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private SchemaInitJobMapper mapper;

	private final LocalDateTime now = LocalDateTime.of(2026, 12, 29, 10, 0);

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("DROP TABLE IF EXISTS schema_init_job");
		// 与 schema-h2.sql 相同，去掉了指向 datasource 的外键
		jdbcTemplate.execute("""
				CREATE TABLE schema_init_job (
				  id BIGINT NOT NULL AUTO_INCREMENT,
				  datasource_id INT NOT NULL,
				  agent_id INT DEFAULT NULL,
				  trigger_type VARCHAR(16) NOT NULL,
				  mode VARCHAR(16) NOT NULL DEFAULT 'FULL',
				  status VARCHAR(16) NOT NULL,
				  phase VARCHAR(16) DEFAULT NULL,
				  table_total INT NOT NULL DEFAULT 0,
				  table_done INT NOT NULL DEFAULT 0,
				  doc_total INT NOT NULL DEFAULT 0,
				  doc_done INT NOT NULL DEFAULT 0,
				  docs_added INT NOT NULL DEFAULT 0,
				  docs_reembedded INT NOT NULL DEFAULT 0,
				  docs_meta_updated INT NOT NULL DEFAULT 0,
				  docs_deleted INT NOT NULL DEFAULT 0,
				  error_msg VARCHAR(1000) DEFAULT NULL,
				  active_key INT DEFAULT NULL,
				  create_time TIMESTAMP(3) NOT NULL,
				  start_time TIMESTAMP(3) DEFAULT NULL,
				  heartbeat_time TIMESTAMP(3) NOT NULL,
				  finish_time TIMESTAMP(3) DEFAULT NULL,
				  PRIMARY KEY (id),
				  CONSTRAINT uk_schema_init_job_active UNIQUE (active_key)
				)
				""");
	}

	private SchemaInitJob insert(int datasourceId, LocalDateTime createTime) {
		SchemaInitJob job = SchemaInitJob.builder()
			.datasourceId(datasourceId)
			.agentId(1L)
			.triggerType("MANUAL")
			.mode("INCREMENTAL")
			.createTime(createTime)
			.build();
		mapper.insert(job);
		return job;
	}

	@Test
	void onlyOneUnfinishedJobPerDatasource() {
		SchemaInitJob first = insert(3, now);
		assertThat(first.getId()).isNotNull();

		assertThatThrownBy(() -> insert(3, now)).isInstanceOf(DuplicateKeyException.class);
		// 别的数据源不受影响
		insert(4, now);

		SchemaInitJob active = mapper.selectActive(3);
		assertThat(active.getId()).isEqualTo(first.getId());
		assertThat(active.getStatus()).isEqualTo("PENDING");
		assertThat(active.getActiveKey()).isEqualTo(3);
	}

	@Test
	void finishedJobReleasesTheDatasource() {
		SchemaInitJob first = insert(3, now);
		assertThat(mapper.markRunning(first.getId(), now)).isEqualTo(1);
		assertThat(mapper.updateResult(first.getId(), 3, 2, 1, 4)).isEqualTo(1);
		assertThat(mapper.finish(first.getId(), "SUCCEEDED", null, now.plusMinutes(1))).isEqualTo(1);

		assertThat(mapper.selectActive(3)).isNull();
		SchemaInitJob second = insert(3, now.plusMinutes(2));
		assertThat(mapper.selectLatest(3).getId()).isEqualTo(second.getId());

		SchemaInitJob done = mapper.selectById(first.getId());
		assertThat(done.getStatus()).isEqualTo("SUCCEEDED");
		assertThat(done.getMode()).isEqualTo("INCREMENTAL");
		assertThat(List.of(done.getDocsAdded(), done.getDocsReembedded(), done.getDocsMetaUpdated(),
				done.getDocsDeleted()))
			.containsExactly(3, 2, 1, 4);
		assertThat(done.getActiveKey()).isNull();
		assertThat(done.getFinishTime()).isEqualTo(now.plusMinutes(1));
		// 已结束的任务不会再被改写
		assertThat(mapper.finish(first.getId(), "FAILED", "x", now.plusMinutes(3))).isZero();
	}

	@Test
	void progressIsOnlyWrittenWhileRunning() {
		SchemaInitJob job = insert(3, now);
		assertThat(mapper.updateProgress(job.getId(), "READING", 10, 2, 0, 0, now)).isZero();

		mapper.markRunning(job.getId(), now);
		assertThat(mapper.updateProgress(job.getId(), "WRITING", 10, 10, 200, 64, now.plusSeconds(5))).isEqualTo(1);

		SchemaInitJob running = mapper.selectById(job.getId());
		assertThat(running.getStatus()).isEqualTo("RUNNING");
		assertThat(running.getPhase()).isEqualTo("WRITING");
		assertThat(running.getTableTotal()).isEqualTo(10);
		assertThat(running.getTableDone()).isEqualTo(10);
		assertThat(running.getDocTotal()).isEqualTo(200);
		assertThat(running.getDocDone()).isEqualTo(64);
		assertThat(running.getStartTime()).isEqualTo(now);
		assertThat(running.getHeartbeatTime()).isEqualTo(now.plusSeconds(5));
	}

	@Test
	void failStaleOnlyAffectsJobsWithAnOldHeartbeat() {
		SchemaInitJob stale = insert(3, now);
		mapper.markRunning(stale.getId(), now);
		SchemaInitJob fresh = insert(4, now);
		mapper.markRunning(fresh.getId(), now);
		mapper.updateProgress(fresh.getId(), "READING", 1, 0, 0, 0, now.plusMinutes(2));

		int failed = mapper.failStale(now.plusMinutes(1), "interrupted", now.plusMinutes(2));

		assertThat(failed).isEqualTo(1);
		SchemaInitJob interrupted = mapper.selectById(stale.getId());
		assertThat(interrupted.getStatus()).isEqualTo("FAILED");
		assertThat(interrupted.getErrorMsg()).isEqualTo("interrupted");
		assertThat(interrupted.getActiveKey()).isNull();
		assertThat(mapper.selectActive(4).getId()).isEqualTo(fresh.getId());
		// 被判定中断的任务不能再开始，也不能被改回成功
		assertThat(mapper.markRunning(stale.getId(), now)).isZero();
		assertThat(mapper.finish(stale.getId(), "SUCCEEDED", null, now)).isZero();
	}

}
