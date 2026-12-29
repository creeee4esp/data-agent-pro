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
package com.alibaba.cloud.ai.dataagent.service.schema;

import com.alibaba.cloud.ai.dataagent.entity.SchemaInitJob;
import com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus;
import com.alibaba.cloud.ai.dataagent.mapper.SchemaInitJobMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.datasource.AgentDatasourceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import com.alibaba.cloud.ai.dataagent.service.schemalink.graph.SchemaGraphCache;
import org.springframework.dao.DuplicateKeyException;

import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus.Mode.INCREMENTAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SchemaInitJobServiceTest {

	@Mock
	private SchemaInitJobMapper mapper;

	@Mock
	private AgentDatasourceService agentDatasourceService;

	@Mock
	private ExecutorService executor;

	@Mock
	private ScheduledExecutorService heartbeat;

	@Mock
	private ScheduledFuture<Object> beat;

	@Mock
	private SchemaGraphCache graphCache;

	private final List<Runnable> heartbeatTasks = new ArrayList<>();

	private SchemaInitJobService service;

	@BeforeEach
	void setUp() {
		DataAgentProperties.SchemaInit config = new DataAgentProperties.SchemaInit();
		config.setStaleAfter(Duration.ofSeconds(60));
		service = new SchemaInitJobService(mapper, agentDatasourceService, graphCache, config, executor, heartbeat);
		// 执行器同步执行，心跳任务先存起来由测试手动触发
		lenient().doAnswer(invocation -> {
			invocation.<Runnable>getArgument(0).run();
			return null;
		}).when(executor).execute(any(Runnable.class));
		lenient().doAnswer(invocation -> {
			heartbeatTasks.add(invocation.getArgument(0));
			return beat;
		}).when(heartbeat).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS));
		lenient().doAnswer(invocation -> {
			invocation.<SchemaInitJob>getArgument(0).setId(11L);
			return 1;
		}).when(mapper).insert(any(SchemaInitJob.class));
		lenient().when(mapper.markRunning(eq(11L), any())).thenReturn(1);
		lenient().when(mapper.finish(eq(11L), any(), any(), any())).thenReturn(1);
	}

	@Test
	void submit_activeJobExists_returnsItWithoutStartingAnother() {
		SchemaInitJob running = SchemaInitJob.builder().id(5L).status("RUNNING").build();
		when(mapper.selectActive(3)).thenReturn(running);

		SchemaInitJobService.Submission submission = service.submit(1L, 3, List.of("orders"),
				SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL);

		assertThat(submission.created()).isFalse();
		assertThat(submission.job()).isSameAs(running);
		verify(mapper, never()).insert(any());
		verify(executor, never()).execute(any());
	}

	@Test
	void submit_failsStaleJobsBeforeLookingForAnActiveOne() {
		service.submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL);

		ArgumentCaptor<LocalDateTime> before = ArgumentCaptor.forClass(LocalDateTime.class);
		ArgumentCaptor<LocalDateTime> now = ArgumentCaptor.forClass(LocalDateTime.class);
		var order = inOrder(mapper);
		order.verify(mapper).failStale(before.capture(), eq(SchemaInitJobService.INTERRUPTED_MESSAGE), now.capture());
		order.verify(mapper).selectActive(3);
		assertThat(Duration.between(before.getValue(), now.getValue())).isEqualTo(Duration.ofSeconds(60));
	}

	@Test
	void submit_concurrentInsert_returnsTheOtherJob() {
		SchemaInitJob other = SchemaInitJob.builder().id(6L).build();
		when(mapper.selectActive(3)).thenReturn(null, other);
		doThrow(new DuplicateKeyException("uk_schema_init_job_active")).when(mapper).insert(any());

		SchemaInitJobService.Submission submission = service.submit(1L, 3, List.of("orders"),
				SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL);

		assertThat(submission.created()).isFalse();
		assertThat(submission.job()).isSameAs(other);
		verify(executor, never()).execute(any());
	}

	@Test
	void submit_createsJobAndRunsItToSuccess() throws Exception {
		SchemaInitJob stored = SchemaInitJob.builder().id(11L).status("SUCCEEDED").build();
		when(mapper.selectById(11L)).thenReturn(stored);

		SchemaInitJobService.Submission submission = service.submit(1L, 3, List.of("orders"),
				SchemaInitJobStatus.Trigger.STARTUP, INCREMENTAL);

		assertThat(submission.created()).isTrue();
		assertThat(submission.job()).isSameAs(stored);
		ArgumentCaptor<SchemaInitJob> inserted = ArgumentCaptor.forClass(SchemaInitJob.class);
		verify(mapper).insert(inserted.capture());
		assertThat(inserted.getValue().getDatasourceId()).isEqualTo(3);
		assertThat(inserted.getValue().getAgentId()).isEqualTo(1L);
		assertThat(inserted.getValue().getTriggerType()).isEqualTo("STARTUP");
		assertThat(inserted.getValue().getCreateTime()).isNotNull();
		verify(agentDatasourceService).initializeSchema(eq(1L), eq(3), eq(List.of("orders")), eq(INCREMENTAL),
				any(SchemaInitProgress.class));
		verify(mapper).finish(eq(11L), eq("SUCCEEDED"), isNull(), any());
		verify(beat).cancel(false);
	}

	@Test
	void run_failure_recordsTheRootCause() throws Exception {
		doThrow(new IllegalStateException("wrapped", new SQLException("Communications link failure")))
			.when(agentDatasourceService)
			.initializeSchema(any(), any(), any(), any(), any());

		service.submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL);

		verify(mapper).finish(eq(11L), eq("FAILED"), eq("SQLException: Communications link failure"), any());
		verify(beat).cancel(false);
	}

	@Test
	void run_jobAlreadyInterrupted_doesNotInitialize() throws Exception {
		when(mapper.markRunning(eq(11L), any())).thenReturn(0);

		service.submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL);

		verify(agentDatasourceService, never()).initializeSchema(any(), any(), any(), any(), any());
		verify(mapper, never()).finish(any(), any(), any(), any());
	}

	@Test
	void run_heartbeatWritesTheProgressReportedSoFar() throws Exception {
		doAnswer(invocation -> {
			SchemaInitProgress progress = invocation.getArgument(4);
			progress.reading(3);
			progress.tableRead();
			progress.tableRead();
			// 心跳在读表阶段触发
			heartbeatTasks.get(0).run();
			progress.tableRead();
			progress.writing(40);
			progress.docsWritten(16);
			progress.docsWritten(16);
			heartbeatTasks.get(0).run();
			progress.docsWritten(8);
			return null;
		}).when(agentDatasourceService).initializeSchema(any(), any(), any(), any(), any());

		service.submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL);

		var order = inOrder(mapper);
		order.verify(mapper).updateProgress(eq(11L), eq("READING"), eq(3), eq(2), eq(0), eq(0), any());
		order.verify(mapper).updateProgress(eq(11L), eq("WRITING"), eq(3), eq(3), eq(40), eq(32), any());
		// 结束前再写一次最终进度
		order.verify(mapper).updateProgress(eq(11L), eq("WRITING"), eq(3), eq(3), eq(40), eq(40), any());
		order.verify(mapper).finish(eq(11L), eq("SUCCEEDED"), isNull(), any());
	}

	@Test
	void run_progressWriteFailure_doesNotFailTheJob() throws Exception {
		when(mapper.updateProgress(anyLong(), any(), anyInt(), anyInt(), anyInt(), anyInt(), any()))
			.thenThrow(new IllegalStateException("db busy"));

		service.submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL);

		verify(mapper).finish(eq(11L), eq("SUCCEEDED"), isNull(), any());
	}

	@Test
	void submit_executorRejects_marksJobFailed() {
		doThrow(new RejectedExecutionException("shutdown")).when(executor).execute(any());

		assertThatThrownBy(
				() -> service.submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL))
			.isInstanceOf(RejectedExecutionException.class);

		verify(mapper).finish(eq(11L), eq("FAILED"), eq(SchemaInitJobService.SHUTTING_DOWN_MESSAGE), any());
	}

	@Test
	void checkStaleJobs_swallowsDatabaseErrors() {
		when(mapper.failStale(any(), any(), any())).thenThrow(new IllegalStateException("table missing"));

		service.checkStaleJobs();

		verify(mapper).failStale(any(), eq(SchemaInitJobService.INTERRUPTED_MESSAGE), any());
	}

	@Test
	void describe_usesInnermostCauseAndTruncates() {
		assertThat(SchemaInitJobService.describe(new RuntimeException(new IllegalArgumentException())))
			.isEqualTo("IllegalArgumentException");
		String longMessage = "x".repeat(2000);
		assertThat(SchemaInitJobService.describe(new IllegalStateException(longMessage)))
			.hasSize(SchemaInitJobService.MAX_ERROR_LENGTH);
	}

	@Test
	void run_recordsSyncResultAndInvalidatesTheGraphCache() throws Exception {
		when(agentDatasourceService.initializeSchema(any(), any(), any(), any(), any()))
			.thenReturn(new SchemaSyncService.SyncResult(5, 2, 7, 1));

		service.submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.MANUAL, SchemaInitJobStatus.Mode.FULL);

		verify(agentDatasourceService).initializeSchema(eq(1L), eq(3), eq(List.of("orders")),
				eq(SchemaInitJobStatus.Mode.FULL), any());
		ArgumentCaptor<SchemaInitJob> inserted = ArgumentCaptor.forClass(SchemaInitJob.class);
		verify(mapper).insert(inserted.capture());
		assertThat(inserted.getValue().getMode()).isEqualTo("FULL");
		var order = inOrder(mapper);
		order.verify(mapper).updateResult(11L, 5, 2, 7, 1);
		order.verify(mapper).finish(eq(11L), eq("SUCCEEDED"), isNull(), any());
		verify(graphCache).invalidate(3);
	}

	@Test
	void run_failure_stillInvalidatesTheGraphCache() throws Exception {
		doThrow(new IllegalStateException("boom")).when(agentDatasourceService)
			.initializeSchema(any(), any(), any(), any(), any());

		service.submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL);

		verify(graphCache).invalidate(3);
		verify(mapper, never()).updateResult(anyLong(), anyInt(), anyInt(), anyInt(), anyInt());
	}

	@Test
	void tablesSavedWhileAJobRuns_resyncsAfterItFinishes() throws Exception {
		SchemaInitJob running = SchemaInitJob.builder().id(5L).status("RUNNING").build();
		when(mapper.selectActive(3)).thenReturn(running, (SchemaInitJob) null);

		SchemaInitJobService.Submission submission = service.submit(2L, 3, List.of("orders", "users"),
				SchemaInitJobStatus.Trigger.TABLES_SAVED, INCREMENTAL);
		assertThat(submission.created()).isFalse();
		verify(executor, never()).execute(any());

		// 执行中的任务（id 5）结束
		when(mapper.markRunning(eq(5L), any())).thenReturn(1);
		service.run(5L, 1L, 3, List.of("orders"), INCREMENTAL);

		verify(agentDatasourceService).initializeSchema(eq(2L), eq(3), eq(List.of("orders", "users")), eq(INCREMENTAL),
				any());
		ArgumentCaptor<SchemaInitJob> inserted = ArgumentCaptor.forClass(SchemaInitJob.class);
		verify(mapper).insert(inserted.capture());
		assertThat(inserted.getValue().getTriggerType()).isEqualTo("TABLES_SAVED");
	}

	@Test
	void manualSubmitWhileAJobRuns_doesNotResync() throws Exception {
		SchemaInitJob running = SchemaInitJob.builder().id(5L).status("RUNNING").build();
		when(mapper.selectActive(3)).thenReturn(running);
		service.submit(2L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.MANUAL, INCREMENTAL);

		when(mapper.markRunning(eq(5L), any())).thenReturn(1);
		service.run(5L, 1L, 3, List.of("orders"), INCREMENTAL);

		verify(mapper, never()).insert(any());
	}

	@Test
	void destroy_stopsBothExecutors() {
		service.destroy();

		verify(executor).shutdownNow();
		verify(heartbeat).shutdownNow();
	}

	@Test
	void jobProgress_isSafeForConcurrentTableReads() throws Exception {
		SchemaInitJobService.JobProgress progress = new SchemaInitJobService.JobProgress();
		progress.reading(1000);
		List<Thread> threads = new ArrayList<>();
		for (int t = 0; t < 4; t++) {
			Thread thread = new Thread(() -> {
				for (int i = 0; i < 250; i++) {
					progress.tableRead();
				}
			});
			threads.add(thread);
			thread.start();
		}
		for (Thread thread : threads) {
			thread.join();
		}
		assertThat(progress.tableDone.get()).isEqualTo(1000);
		assertThat(progress.phase).isEqualTo(SchemaInitJobStatus.Phase.READING);
	}

}
