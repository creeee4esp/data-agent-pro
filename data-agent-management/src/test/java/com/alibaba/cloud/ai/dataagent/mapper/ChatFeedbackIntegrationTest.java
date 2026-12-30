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

import com.alibaba.cloud.ai.dataagent.entity.ChatFeedback;
import com.alibaba.cloud.ai.dataagent.entity.ChatSession;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.chat.TurnArtifactService;
import com.alibaba.cloud.ai.dataagent.service.chat.TurnService;
import com.alibaba.cloud.ai.dataagent.service.feedback.FeedbackServiceTestSupport;
import com.alibaba.cloud.ai.dataagent.service.feedback.FeedbackService;
import com.alibaba.cloud.ai.dataagent.service.feedback.LangfuseScoreClient;
import com.alibaba.cloud.ai.dataagent.service.graph.Context.TurnHistory;
import com.alibaba.cloud.ai.dataagent.vo.FeedbackStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 回答评分在 H2 上走一遍：{@link ChatFeedbackMapper} 的 SQL、{@link FeedbackService}
 * 的资格判断、改分和同步（rating spec 第 6 节）。
 */
@MybatisTest
class ChatFeedbackIntegrationTest {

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

	@Autowired
	private ChatFeedbackMapper feedbackMapper;

	private TurnService turnService;

	private LangfuseScoreClient scoreClient;

	private FeedbackService feedbackService;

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
		jdbcTemplate.execute("CREATE TABLE chat_feedback (id BIGINT AUTO_INCREMENT PRIMARY KEY, "
				+ "turn_id VARCHAR(36) NOT NULL, trace_id VARCHAR(32), score TINYINT NOT NULL, "
				+ "version INT NOT NULL DEFAULT 1, langfuse_synced TINYINT NOT NULL DEFAULT 0, "
				+ "create_time TIMESTAMP(3) NOT NULL, update_time TIMESTAMP(3) NOT NULL, "
				+ "CONSTRAINT uk_chat_feedback_turn UNIQUE (turn_id), "
				+ "FOREIGN KEY (turn_id) REFERENCES chat_turn(id) ON DELETE CASCADE)");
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
		scoreClient = mock(LangfuseScoreClient.class);
		when(scoreClient.isEnabled()).thenReturn(true);
		when(scoreClient.send(anyString(), anyString(), anyInt())).thenReturn(true);
		feedbackService = FeedbackServiceTestSupport.synchronous(turnMapper, feedbackMapper, scoreClient);
	}

	private ChatTurn completedTurn(String question, String threadId, String traceId) {
		ChatTurn turn = turnService.startTurn("s1", "1", question, threadId);
		turnService.completed(threadId, traceId);
		return turnMapper.selectById(turn.getId());
	}

	private static int status(Runnable call) {
		try {
			call.run();
			return 200;
		}
		catch (ResponseStatusException e) {
			return e.getStatusCode().value();
		}
	}

	@Test
	void firstRating_isSavedAndSyncedToLangfuse() {
		ChatTurn turn = completedTurn("各月销售额", "g1", "trace-1");

		FeedbackStatus result = feedbackService.rate("s1", turn.getId(), 4);

		assertThat(result.getScore()).isEqualTo(4);
		ChatFeedback saved = feedbackMapper.selectByTurn(turn.getId());
		assertThat(saved.getScore()).isEqualTo(4);
		assertThat(saved.getTraceId()).isEqualTo("trace-1");
		assertThat(saved.getVersion()).isEqualTo(1);
		assertThat(saved.getLangfuseSynced()).isTrue();
		verify(scoreClient).send("user_rating-" + turn.getId(), "trace-1", 4);
	}

	@Test
	void rerating_overwritesTheSameRow_andBumpsTheVersion() {
		ChatTurn turn = completedTurn("各月销售额", "g1", "trace-1");
		feedbackService.rate("s1", turn.getId(), 4);
		when(scoreClient.send(anyString(), anyString(), eq(2))).thenReturn(false);

		feedbackService.rate("s1", turn.getId(), 2);

		ChatFeedback saved = feedbackMapper.selectByTurn(turn.getId());
		assertThat(saved.getScore()).isEqualTo(2);
		assertThat(saved.getVersion()).isEqualTo(2);
		// 同步失败：评分照常保存，标记为未同步
		assertThat(saved.getLangfuseSynced()).isFalse();
		assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM chat_feedback", Integer.class)).isEqualTo(1);
	}

	@Test
	void markSynced_onlyForTheVersionThatWasSent() {
		ChatTurn turn = completedTurn("q", "g1", "trace-1");
		when(scoreClient.send(anyString(), anyString(), anyInt())).thenReturn(false);
		feedbackService.rate("s1", turn.getId(), 3);
		feedbackService.rate("s1", turn.getId(), 5);

		assertThat(feedbackMapper.markSynced(turn.getId(), 1)).isZero();
		assertThat(feedbackMapper.markSynced(turn.getId(), 2)).isEqualTo(1);
		assertThat(feedbackMapper.selectByTurn(turn.getId()).getLangfuseSynced()).isTrue();
	}

	@Test
	void onlyTheLatestCompletedTurnCanBeRated() {
		ChatTurn first = completedTurn("q1", "g1", "trace-1");
		ChatTurn second = turnService.startTurn("s1", "1", "q2", "g2");

		// 新问题正在运行：旧的一轮不能打分，正在运行的这一轮也不能
		assertThat(status(() -> feedbackService.rate("s1", first.getId(), 4))).isEqualTo(HttpStatus.CONFLICT.value());
		assertThat(status(() -> feedbackService.rate("s1", second.getId(), 4))).isEqualTo(HttpStatus.CONFLICT.value());

		// 新问题失败了：旧的一轮也不会重新变得能打分
		turnService.failed("g2");
		assertThat(status(() -> feedbackService.rate("s1", first.getId(), 4))).isEqualTo(HttpStatus.CONFLICT.value());

		ChatTurn third = completedTurn("q3", "g3", "trace-3");
		assertThat(status(() -> feedbackService.rate("s1", third.getId(), 4))).isEqualTo(200);
	}

	@Test
	void waitingForReview_cannotBeRated() {
		ChatTurn turn = turnService.startTurn("s1", "1", "q", "g1");
		turnService.waitingReview("g1");

		assertThat(status(() -> feedbackService.rate("s1", turn.getId(), 4))).isEqualTo(HttpStatus.CONFLICT.value());
	}

	@Test
	void turnOfAnotherSession_isNotFound_andBadScoresAreRejected() {
		ChatTurn turn = completedTurn("q", "g1", "trace-1");
		sessionMapper.insert(ChatSession.builder().id("s2").agentId(1).status("active").build());

		assertThat(status(() -> feedbackService.rate("s2", turn.getId(), 4))).isEqualTo(HttpStatus.NOT_FOUND.value());
		assertThat(status(() -> feedbackService.rate("s1", "missing", 4))).isEqualTo(HttpStatus.NOT_FOUND.value());
		assertThat(status(() -> feedbackService.rate("s1", turn.getId(), 0))).isEqualTo(HttpStatus.BAD_REQUEST.value());
		assertThat(status(() -> feedbackService.rate("s1", turn.getId(), 6))).isEqualTo(HttpStatus.BAD_REQUEST.value());
		assertThat(status(() -> feedbackService.rate("s1", turn.getId(), null)))
			.isEqualTo(HttpStatus.BAD_REQUEST.value());
		assertThat(feedbackMapper.selectByTurn(turn.getId())).isNull();
	}

	@Test
	void withoutTrace_ratingIsKeptButNotSynced() {
		ChatTurn turn = completedTurn("q", "g1", null);

		feedbackService.rate("s1", turn.getId(), 5);

		ChatFeedback saved = feedbackMapper.selectByTurn(turn.getId());
		assertThat(saved.getScore()).isEqualTo(5);
		assertThat(saved.getTraceId()).isNull();
		assertThat(saved.getLangfuseSynced()).isFalse();
		verify(scoreClient, never()).send(anyString(), anyString(), anyInt());
	}

	@Test
	void langfuseDisabled_ratingIsKeptButNotSynced() {
		when(scoreClient.isEnabled()).thenReturn(false);
		ChatTurn turn = completedTurn("q", "g1", "trace-1");

		feedbackService.rate("s1", turn.getId(), 3);

		assertThat(feedbackMapper.selectByTurn(turn.getId()).getLangfuseSynced()).isFalse();
		verify(scoreClient, never()).send(anyString(), anyString(), anyInt());
	}

	@Test
	void latest_reportsWhetherTheLatestTurnCanBeRatedAndItsScore() {
		assertThat(feedbackService.latest("s1")).isEqualTo(new FeedbackStatus(null, false, null));

		ChatTurn turn = completedTurn("q", "g1", "trace-1");
		assertThat(feedbackService.latest("s1")).isEqualTo(new FeedbackStatus(turn.getId(), true, null));

		feedbackService.rate("s1", turn.getId(), 4);
		assertThat(feedbackService.latest("s1")).isEqualTo(new FeedbackStatus(turn.getId(), true, 4));

		ChatTurn running = turnService.startTurn("s1", "1", "q2", "g2");
		assertThat(feedbackService.latest("s1")).isEqualTo(new FeedbackStatus(running.getId(), false, null));
	}

	@Test
	void deletingTheTurn_deletesItsRating() {
		ChatTurn turn = completedTurn("q", "g1", "trace-1");
		feedbackService.rate("s1", turn.getId(), 4);

		jdbcTemplate.update("DELETE FROM chat_turn WHERE id = ?", turn.getId());

		assertThat(feedbackMapper.selectByTurn(turn.getId())).isNull();
	}

	@Test
	void ratingsStayOutOfTheMultiTurnContext() {
		ChatTurn turn = completedTurn("各月销售额", "g1", "trace-1");
		feedbackService.rate("s1", turn.getId(), 1);

		TurnHistory history = new TurnHistory(turnMapper, artifactMapper, new DataAgentProperties());
		String card = history.format(history.completedAfter("s1", 0).get(0), TurnHistory.Detail.LATEST);

		assertThat(card).isEqualTo("第 1 轮问：各月销售额");
	}

	@Test
	void scoreIdIsFixedPerTurn() {
		assertThatThrownBy(() -> feedbackService.rate("s1", "missing", 4)).isInstanceOf(ResponseStatusException.class);
		assertThat(FeedbackServiceTestSupport.scoreId("t-1")).isEqualTo("user_rating-t-1");
	}

}
