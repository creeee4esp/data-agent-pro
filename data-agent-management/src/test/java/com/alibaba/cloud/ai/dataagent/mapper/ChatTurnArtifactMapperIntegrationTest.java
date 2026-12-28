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

import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.dataagent.entity.ChatTurnArtifact;
import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.service.chat.TurnArtifactService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link ChatTurnArtifactMapper} 的 SQL 在 H2 上实际执行，并通过 {@link TurnArtifactService} 验证覆盖写入。
 */
@MybatisTest
class ChatTurnArtifactMapperIntegrationTest {

	/** 和 schema-h2.sql 一致：payload 用 TEXT */
	static final String CREATE_ARTIFACT_TABLE = "CREATE TABLE chat_turn_artifact (id BIGINT AUTO_INCREMENT PRIMARY KEY, "
			+ "turn_id VARCHAR(36) NOT NULL, kind VARCHAR(32) NOT NULL, step_no INT NOT NULL DEFAULT 0, "
			+ "payload_version INT NOT NULL DEFAULT 1, payload TEXT NOT NULL, update_time TIMESTAMP(3) NOT NULL, "
			+ "CONSTRAINT uk_chat_turn_artifact UNIQUE (turn_id, kind, step_no))";

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ChatTurnArtifactMapper mapper;

	private TurnArtifactService service;

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_turn_artifact");
		jdbcTemplate.execute(CREATE_ARTIFACT_TABLE);
		service = new TurnArtifactService(mapper);
	}

	@Test
	void save_insertsThenOverwritesTheSameRow() {
		service.save("t1", ArtifactKind.SQL, 1, Map.of("sql", "SELECT 1"));
		Long firstId = mapper.selectByTurn("t1").get(0).getId();

		service.save("t1", ArtifactKind.SQL, 1, Map.of("sql", "SELECT 2"));

		List<ChatTurnArtifact> rows = mapper.selectByTurn("t1");
		assertThat(rows).hasSize(1);
		assertThat(rows.get(0).getId()).isEqualTo(firstId);
		assertThat(rows.get(0).getPayload()).isEqualTo("{\"sql\":\"SELECT 2\"}");
		assertThat(rows.get(0).getPayloadVersion()).isEqualTo(1);
		assertThat(rows.get(0).getUpdateTime()).isNotNull();
	}

	@Test
	void save_keepsDifferentKindsAndStepsApart() {
		service.save("t1", ArtifactKind.SQL, 1, Map.of("sql", "a"));
		service.save("t1", ArtifactKind.SQL, 2, Map.of("sql", "b"));
		service.save("t1", ArtifactKind.RESULT, 1, Map.of("rowCount", 3));
		service.save("t1", ArtifactKind.PLAN, 0, Map.of("steps", List.of()));
		service.save("t2", ArtifactKind.PLAN, 0, Map.of("steps", List.of()));

		assertThat(mapper.selectByTurn("t1")).extracting(a -> a.getKind() + "#" + a.getStepNo())
			.containsExactly("PLAN#0", "RESULT#1", "SQL#1", "SQL#2");
	}

	@Test
	void clearSteps_onlyRemovesStepLevelArtifactsOfThatTurn() {
		service.save("t1", ArtifactKind.PLAN, 0, Map.of("steps", List.of()));
		service.save("t1", ArtifactKind.SCHEMA, 0, Map.of("tables", List.of()));
		service.save("t1", ArtifactKind.SQL, 1, Map.of("sql", "a"));
		service.save("t1", ArtifactKind.RESULT, 1, Map.of("rowCount", 1));
		service.save("t2", ArtifactKind.SQL, 1, Map.of("sql", "other turn"));

		service.clearSteps("t1");

		assertThat(mapper.selectByTurn("t1")).extracting(ChatTurnArtifact::getKind).containsExactly("PLAN", "SCHEMA");
		assertThat(mapper.selectByTurn("t2")).hasSize(1);
	}

	@Test
	void save_withoutTurnOrPayload_doesNothing() {
		service.save(null, ArtifactKind.PLAN, 0, Map.of());
		service.save("t1", ArtifactKind.PLAN, 0, null);
		service.clearSteps(null);

		assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM chat_turn_artifact", Integer.class)).isZero();
	}

}
