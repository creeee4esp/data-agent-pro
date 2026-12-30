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
import java.util.Map;

import com.alibaba.cloud.ai.dataagent.entity.ChatMessage;
import com.alibaba.cloud.ai.dataagent.entity.ChatSession;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurnArtifact;
import com.alibaba.cloud.ai.dataagent.service.chat.TurnArtifactService;
import com.alibaba.cloud.ai.dataagent.service.chat.TurnService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * {@link ChatTurnMapper} 的 SQL 在 H2 上实际执行，并通过 {@link TurnService} 走一遍轮次的创建和状态流转。
 */
@MybatisTest
class ChatTurnMapperIntegrationTest {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private ChatTurnMapper turnMapper;

	@Autowired
	private ChatSessionMapper sessionMapper;

	@Autowired
	private ChatMessageMapper messageMapper;

	@Autowired
	private ChatTurnArtifactMapper artifactMapper;

	private TurnService turnService;

	@BeforeEach
	void setUp() {
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_feedback");
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_turn_artifact");
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_message");
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_turn");
		jdbcTemplate.execute("DROP TABLE IF EXISTS chat_session");
		jdbcTemplate.execute("CREATE TABLE chat_session (id VARCHAR(36) PRIMARY KEY, agent_id INT NOT NULL, "
				+ "title VARCHAR(255), status VARCHAR(50), is_pinned TINYINT, user_id BIGINT, "
				+ "create_time TIMESTAMP, update_time TIMESTAMP)");
		jdbcTemplate.execute("CREATE TABLE chat_message (id BIGINT AUTO_INCREMENT PRIMARY KEY, "
				+ "session_id VARCHAR(36) NOT NULL, turn_id VARCHAR(36), role VARCHAR(20) NOT NULL, "
				+ "content TEXT NOT NULL, message_type VARCHAR(50), metadata TEXT, create_time TIMESTAMP)");
		jdbcTemplate.execute("CREATE TABLE chat_turn (id VARCHAR(36) PRIMARY KEY, session_id VARCHAR(36) NOT NULL, "
				+ "turn_no INT NOT NULL, question TEXT NOT NULL, status VARCHAR(16) NOT NULL, thread_id VARCHAR(36), "
				+ "trace_id VARCHAR(32), parent_turn_id VARCHAR(36), follow_up_type VARCHAR(16), datasource_id INT, "
				+ "create_time TIMESTAMP(3) NOT NULL, finish_time TIMESTAMP(3), "
				+ "CONSTRAINT uk_chat_turn_session_no UNIQUE (session_id, turn_no))");
		jdbcTemplate.execute(ChatTurnArtifactMapperIntegrationTest.CREATE_ARTIFACT_TABLE);
		LocalDateTime now = LocalDateTime.now();
		sessionMapper.insert(ChatSession.builder()
			.id("s1")
			.agentId(1)
			.title("新会话")
			.status("active")
			.createTime(now)
			.updateTime(now)
			.build());
		turnService = new TurnService(turnMapper, sessionMapper, messageMapper,
				new TurnArtifactService(artifactMapper));
	}

	@Test
	void recordSteering_writesMergedHintsAsOneArtifact() {
		ChatTurn turn = turnService.startTurn("s1", "1", "q", "g1");

		turnService.recordSteering(turn.getId(), List.of(Map.of("seq", 1, "text", "扣掉退款")));
		turnService.recordSteering(turn.getId(),
				List.of(Map.of("seq", 1, "text", "扣掉退款"), Map.of("seq", 2, "text", "按周")));
		turnService.recordSteering(turn.getId(), List.of());

		List<ChatTurnArtifact> artifacts = artifactMapper.selectByTurn(turn.getId());
		assertThat(artifacts).hasSize(1);
		assertThat(artifacts.get(0).getKind()).isEqualTo("STEERING");
		assertThat(artifacts.get(0).getPayload()).contains("按周").contains("\"items\"");
	}

	@Test
	void startTurn_recordsTheActiveDatasource() {
		AgentDatasourceMapper datasources = org.mockito.Mockito.mock(AgentDatasourceMapper.class);
		org.mockito.Mockito.when(datasources.selectActiveDatasourceIdByAgentId(1L)).thenReturn(3);
		turnService.setAgentDatasourceMapper(datasources);

		ChatTurn turn = turnService.startTurn("s1", "1", "各月销售额", "g1");

		assertThat(turnMapper.selectById(turn.getId()).getDatasourceId()).isEqualTo(3);
	}

	@Test
	void startTurn_numbersTurnsPerSession_cancelsTheOpenOne_andWritesUserMessage() {
		ChatTurn first = turnService.startTurn("s1", "1", "各月销售额", "g1");
		ChatTurn second = turnService.startTurn("s1", "1", "只看华东", "g2");

		assertThat(first.getTurnNo()).isEqualTo(1);
		assertThat(second.getTurnNo()).isEqualTo(2);
		assertThat(turnMapper.selectById(first.getId()).getStatus()).isEqualTo("CANCELLED");
		assertThat(turnMapper.selectById(first.getId()).getFinishTime()).isNotNull();
		assertThat(turnMapper.selectById(second.getId()).getStatus()).isEqualTo("RUNNING");

		List<ChatMessage> messages = messageMapper.selectBySessionId("s1");
		assertThat(messages).extracting(ChatMessage::getTurnId).containsExactly(first.getId(), second.getId());
		assertThat(messages).extracting(ChatMessage::getRole).containsOnly("user");
		assertThat(messages).extracting(ChatMessage::getContent).containsExactly("各月销售额", "只看华东");
	}

	@Test
	void startTurn_unknownConversation_createsTheSession() {
		ChatTurn turn = turnService.startTurn("api-conv", "7", "x".repeat(80), "g1");

		ChatSession session = sessionMapper.selectBySessionId("api-conv");
		assertThat(session).isNotNull();
		assertThat(session.getAgentId()).isEqualTo(7);
		assertThat(session.getTitle()).hasSize(50);
		assertThat(turn.getTurnNo()).isEqualTo(1);
	}

	@Test
	void pauseResumeWithFork_updatesStatusAndThread() {
		ChatTurn turn = turnService.startTurn("s1", "1", "q", "g1");

		turnService.paused("g1");
		assertThat(turnMapper.selectById(turn.getId()).getStatus()).isEqualTo("PAUSED");

		turnService.resumed("g1", "g2");
		ChatTurn resumed = turnMapper.selectById(turn.getId());
		assertThat(resumed.getStatus()).isEqualTo("RUNNING");
		assertThat(resumed.getThreadId()).isEqualTo("g2");

		// 旧 thread 的回调来晚了：按 g1 找不到轮次，不会改动
		turnService.completed("g1", "stale-trace");
		assertThat(turnMapper.selectById(turn.getId()).getStatus()).isEqualTo("RUNNING");

		turnService.completed("g2", "trace-c");
		ChatTurn done = turnMapper.selectById(turn.getId());
		assertThat(done.getStatus()).isEqualTo("COMPLETED");
		assertThat(done.getTraceId()).isEqualTo("trace-c");
		assertThat(done.getFinishTime()).isNotNull();
	}

	@Test
	void reviewWaitAndApproval_keepTheThread() {
		ChatTurn turn = turnService.startTurn("s1", "1", "q", "g1");

		turnService.waitingReview("g1");
		ChatTurn waiting = turnMapper.selectById(turn.getId());
		assertThat(waiting.getStatus()).isEqualTo("WAITING_REVIEW");
		assertThat(waiting.getThreadId()).isEqualTo("g1");

		turnService.resumedFromReview("g1");
		assertThat(turnMapper.selectById(turn.getId()).getStatus()).isEqualTo("RUNNING");
	}

	@Test
	void transitions_onlyApplyFromTheExpectedStatus() {
		ChatTurn turn = turnService.startTurn("s1", "1", "q", "g1");

		// 不是 PAUSED，不能恢复；不是 WAITING_REVIEW，不能按审批继续
		turnService.resumed("g1", "g2");
		turnService.resumedFromReview("g1");
		assertThat(turnMapper.selectById(turn.getId()).getThreadId()).isEqualTo("g1");

		turnService.cancelled("g1");
		assertThat(turnMapper.selectById(turn.getId()).getStatus()).isEqualTo("CANCELLED");

		// 终态之后什么都不会再改
		turnService.completed("g1", "t");
		turnService.failed("g1");
		turnService.paused("g1");
		ChatTurn after = turnMapper.selectById(turn.getId());
		assertThat(after.getStatus()).isEqualTo("CANCELLED");
		assertThat(after.getTraceId()).isNull();
	}

	@Test
	void expireInterrupted_onlyTouchesRunningAndPaused() {
		ChatTurn running = turnService.startTurn("s1", "1", "q1", "g1");
		sessionMapper.insert(ChatSession.builder().id("s2").agentId(1).status("active").build());
		ChatTurn reviewing = turnService.startTurn("s2", "1", "q2", "g2");
		turnService.waitingReview("g2");

		turnService.expireInterruptedTurns();

		assertThat(turnMapper.selectById(running.getId()).getStatus()).isEqualTo("EXPIRED");
		assertThat(turnMapper.selectById(reviewing.getId()).getStatus()).isEqualTo("WAITING_REVIEW");
	}

	@Test
	void findOpenTurnAndBelongsTo() {
		ChatTurn turn = turnService.startTurn("s1", "1", "q", "g1");

		assertThat(turnService.findOpenTurn("s1").getId()).isEqualTo(turn.getId());
		assertThat(turnService.belongsTo(turn.getId(), "s1")).isTrue();
		assertThat(turnService.belongsTo(turn.getId(), "other")).isFalse();
		assertThat(turnService.belongsTo("missing", "s1")).isFalse();

		turnService.failed("g1");
		assertThat(turnService.findOpenTurn("s1")).isNull();
	}

	private ChatTurn completedTurn(String question, String threadId, boolean withSchema, boolean withSql) {
		ChatTurn turn = turnService.startTurn("s1", "1", question, threadId);
		TurnArtifactService artifacts = new TurnArtifactService(artifactMapper);
		if (withSchema) {
			artifacts.save(turn.getId(), com.alibaba.cloud.ai.dataagent.enums.ArtifactKind.SCHEMA, 0,
					Map.of("tables", List.of()));
		}
		if (withSql) {
			artifacts.save(turn.getId(), com.alibaba.cloud.ai.dataagent.enums.ArtifactKind.SQL, 1,
					Map.of("sql", "SELECT 1"));
		}
		turnService.completed(threadId, "t");
		return turn;
	}

	@Test
	void selectCompletedIndex_listsCompletedTurnsWithTheirArtifactCounts() {
		ChatTurn first = completedTurn("q1", "g1", true, true);
		ChatTurn chat = completedTurn("闲聊", "g2", false, false);
		ChatTurn schemaOnly = completedTurn("只有选表", "g3", true, false);
		turnService.startTurn("s1", "1", "进行中", "g4");

		List<com.alibaba.cloud.ai.dataagent.entity.ChatTurnIndexRow> rows = turnMapper.selectCompletedIndex("s1");

		assertThat(rows).extracting(com.alibaba.cloud.ai.dataagent.entity.ChatTurnIndexRow::getId)
			.containsExactly(first.getId(), chat.getId(), schemaOnly.getId());
		assertThat(rows.get(0).getTurnNo()).isEqualTo(1);
		assertThat(rows.get(0).getFinishTime()).isNotNull();
		assertThat(rows.get(0).getSchemaCount()).isEqualTo(1);
		assertThat(rows.get(0).getSqlCount()).isEqualTo(1);
		assertThat(rows.get(1).getSchemaCount()).isZero();
		assertThat(rows.get(2).getSqlCount()).isZero();
	}

	@Test
	void recordFollowUp_writesParentAndType() {
		ChatTurn base = completedTurn("q1", "g1", true, true);
		ChatTurn turn = turnService.startTurn("s1", "1", "只看华东", "g2");

		turnService.recordFollowUp(turn.getId(), base.getId(), "REFINE");

		ChatTurn saved = turnMapper.selectById(turn.getId());
		assertThat(saved.getParentTurnId()).isEqualTo(base.getId());
		assertThat(saved.getFollowUpType()).isEqualTo("REFINE");
	}

}
