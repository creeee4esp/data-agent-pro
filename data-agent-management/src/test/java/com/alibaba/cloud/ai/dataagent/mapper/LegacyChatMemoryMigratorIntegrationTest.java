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

import java.time.LocalDateTime;
import java.util.List;

import com.alibaba.cloud.ai.dataagent.entity.ChatSession;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurnArtifact;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.chat.TurnArtifactService;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.LegacyChatMemoryMigrator;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link LegacyChatMemoryMigrator}：旧聊天记忆迁成问答轮次，迁移后能直接生成多轮历史；可以重复执行。
 */
@MybatisTest
class LegacyChatMemoryMigratorIntegrationTest {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ChatSessionMapper sessionMapper;

	@Autowired
	private ChatTurnMapper turnMapper;

	@Autowired
	private ChatTurnArtifactMapper artifactMapper;

	private InMemoryChatMemoryRepository memory;

	private LegacyChatMemoryMigrator migrator;

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_feedback");
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_turn_artifact");
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_turn");
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_session");
		jdbcTemplate.execute("CREATE TABLE chat_session (id VARCHAR(36) PRIMARY KEY, agent_id INT NOT NULL, "
				+ "title VARCHAR(255), status VARCHAR(50), is_pinned TINYINT, user_id BIGINT, "
				+ "create_time TIMESTAMP, update_time TIMESTAMP)");
		jdbcTemplate.execute("CREATE TABLE chat_turn (id VARCHAR(36) PRIMARY KEY, session_id VARCHAR(36) NOT NULL, "
				+ "turn_no INT NOT NULL, question TEXT NOT NULL, status VARCHAR(16) NOT NULL, thread_id VARCHAR(36), "
				+ "trace_id VARCHAR(32), parent_turn_id VARCHAR(36), follow_up_type VARCHAR(16), "
				+ "create_time TIMESTAMP(3) NOT NULL, finish_time TIMESTAMP(3), "
				+ "CONSTRAINT uk_chat_turn_session_no UNIQUE (session_id, turn_no))");
		jdbcTemplate.execute(ChatTurnArtifactMapperIntegrationTest.CREATE_ARTIFACT_TABLE);
		LocalDateTime now = LocalDateTime.now();
		for (String id : List.of("s1", "s2")) {
			sessionMapper.insert(
					ChatSession.builder().id(id).agentId(1).status("active").createTime(now).updateTime(now).build());
		}
		memory = new InMemoryChatMemoryRepository();
		migrator = new LegacyChatMemoryMigrator(memory, sessionMapper, turnMapper,
				new TurnArtifactService(artifactMapper));
	}

	@Test
	void legacyPairsBecomeCompletedTurnsInOrder() {
		memory.saveAll("s1", List.of(new UserMessage("Q1"), new AssistantMessage("P1"), new UserMessage("Q2"),
				new AssistantMessage("P2")));

		migrator.migrateAll();

		List<ChatTurn> turns = turnMapper.selectCompletedAfter("s1", 0);
		assertThat(turns).extracting(ChatTurn::getTurnNo).containsExactly(1, 2);
		assertThat(turns).extracting(ChatTurn::getQuestion).containsExactly("Q1", "Q2");
		assertThat(turns.get(0).getFinishTime()).isNotNull();
		List<ChatTurnArtifact> artifacts = artifactMapper.selectByTurn(turns.get(1).getId());
		assertThat(artifacts).hasSize(1);
		assertThat(artifacts.get(0).getKind()).isEqualTo("PLAN");
		assertThat(artifacts.get(0).getPayload()).isEqualTo("{\"legacyText\":\"P2\"}");

		// 迁移出的轮次直接进入多轮历史
		TurnHistory history = new TurnHistory(turnMapper, artifactMapper, new DataAgentProperties());
		assertThat(history.format(history.completedAfter("s1", 0).get(1), TurnHistory.Detail.CONTEXT))
			.isEqualTo("第 2 轮问：Q2\n  思路：P2");
	}

	@Test
	void runningTwice_doesNotDuplicate() {
		memory.saveAll("s1", List.of(new UserMessage("Q1"), new AssistantMessage("P1")));

		migrator.migrateAll();
		migrator.migrateAll();

		assertThat(turnMapper.countCompletedAfter("s1", 0)).isEqualTo(1);
	}

	@Test
	void sessionsAlreadyUsingTurns_orWithoutASession_areSkipped() {
		memory.saveAll("s2", List.of(new UserMessage("old"), new AssistantMessage("old plan")));
		turnMapper.insertFinished(ChatTurn.builder()
			.id("existing")
			.sessionId("s2")
			.turnNo(1)
			.question("new")
			.status("COMPLETED")
			.createTime(LocalDateTime.now())
			.finishTime(LocalDateTime.now())
			.build());
		memory.saveAll("api-only", List.of(new UserMessage("q"), new AssistantMessage("p")));

		migrator.migrateAll();

		assertThat(turnMapper.selectCompletedAfter("s2", 0)).extracting(ChatTurn::getQuestion).containsExactly("new");
		assertThat(turnMapper.maxTurnNo("api-only")).isZero();
	}

	@Test
	void unansweredQuestions_areNotMigrated() {
		memory.saveAll("s1", List.of(new UserMessage("Q1"), new AssistantMessage("P1"), new UserMessage("dangling")));

		migrator.migrateAll();

		assertThat(turnMapper.countCompletedAfter("s1", 0)).isEqualTo(1);
	}

}
