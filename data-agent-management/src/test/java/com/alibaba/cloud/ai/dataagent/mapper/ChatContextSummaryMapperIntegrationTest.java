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
package com.alibaba.cloud.ai.dataagent.mapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;

import com.alibaba.cloud.ai.dataagent.entity.ChatContextSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

@MybatisTest
class ChatContextSummaryMapperIntegrationTest {

	private static final String ID = "conv-1";

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ChatContextSummaryMapper mapper;

	private final LocalDateTime now = LocalDateTime.now();

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_context_summary");
		jdbcTemplate.execute("CREATE TABLE chat_context_summary (conversation_id VARCHAR(64) PRIMARY KEY, "
				+ "summary TEXT, covered_until_turn_no INT NOT NULL DEFAULT 0, version INT NOT NULL DEFAULT 0, "
				+ "lease_token VARCHAR(36), lease_until TIMESTAMP, update_time TIMESTAMP)");
		mapper.insertEmpty(ID, now);
	}

	@Test
	void insertEmptyTwiceThrowsDuplicateKey() {
		assertThatThrownBy(() -> mapper.insertEmpty(ID, now)).isInstanceOf(DuplicateKeyException.class);
	}

	@Test
	void onlyOneLeaseUntilItExpires() {
		assertThat(mapper.claimLease(ID, "a", now.plusMinutes(2), now)).isEqualTo(1);
		assertThat(mapper.claimLease(ID, "b", now.plusMinutes(2), now)).isZero();
		// 租约过期后可以被接管
		assertThat(mapper.claimLease(ID, "b", now.plusMinutes(5), now.plusMinutes(3))).isEqualTo(1);
		// 原持有者释放不了别人的租约
		assertThat(mapper.releaseLease(ID, "a")).isZero();
		assertThat(mapper.releaseLease(ID, "b")).isEqualTo(1);
	}

	@Test
	void updateSummaryChecksVersionAndLease() {
		mapper.claimLease(ID, "a", now.plusMinutes(2), now);

		assertThat(mapper.updateSummary(ID, "s", 11, 7, "a", now)).isZero();
		assertThat(mapper.updateSummary(ID, "s", 11, 0, "b", now)).isZero();
		assertThat(mapper.updateSummary(ID, "s", 11, 0, "a", now)).isEqualTo(1);

		ChatContextSummary row = mapper.selectByConversationId(ID);
		assertThat(row.getSummary()).isEqualTo("s");
		assertThat(row.getCoveredUntilTurnNo()).isEqualTo(11);
		assertThat(row.getVersion()).isEqualTo(1);
		assertThat(row.getLeaseToken()).isNull();
		// 同一结果再写一次：版本号已变，不会重复写入
		assertThat(mapper.updateSummary(ID, "s", 11, 0, "a", now)).isZero();
	}

	@Test
	void deleteRemovesRow() {
		assertThat(mapper.deleteByConversationId(ID)).isEqualTo(1);
		assertThat(mapper.selectByConversationId(ID)).isNull();
	}

}
