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
import com.alibaba.cloud.ai.dataagent.service.schemalink.graph.SchemaGraphCache;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 数据源初始化后台任务（docs/specs/2026-12-29-schema-init-job-spec.md 第 4 节）。
 * <ul>
 * <li>提交后立即返回，初始化在专用线程池里执行，不占用请求线程，也不和对话、检索共用 dbOperationExecutor；</li>
 * <li>一个数据源同一时间只有一个未结束的任务，由 schema_init_job.active_key 的唯一索引保证；</li>
 * <li>执行线程只更新内存里的进度，定时器每隔 heartbeatInterval 把进度和心跳写进数据库；</li>
 * <li>心跳超过 staleAfter 没有更新的任务判定为中断，标记为失败。</li>
 * </ul>
 */
@Slf4j
@Service
public class SchemaInitJobService implements DisposableBean {

	static final String INTERRUPTED_MESSAGE = "任务中断（服务重启或进程退出），请重试";

	static final String SHUTTING_DOWN_MESSAGE = "服务正在关闭，未能开始初始化，请重试";

	static final int MAX_ERROR_LENGTH = 1000;

	private final SchemaInitJobMapper mapper;

	private final AgentDatasourceService agentDatasourceService;

	private final SchemaGraphCache schemaGraphCache;

	private final DataAgentProperties.SchemaInit config;

	private final ExecutorService executor;

	private final ScheduledExecutorService heartbeat;

	/**
	 * 保存选表时数据源已有任务在执行：记下最近一次请求，任务结束后再同步一次（incremental sync spec 第 7 节）。只在本进程内记录。
	 */
	private final Map<Integer, Resync> pendingResync = new ConcurrentHashMap<>();

	@Autowired
	public SchemaInitJobService(SchemaInitJobMapper mapper, AgentDatasourceService agentDatasourceService,
			SchemaGraphCache schemaGraphCache, DataAgentProperties properties) {
		this(mapper, agentDatasourceService, schemaGraphCache, properties.getSchemaInit(),
				newExecutor(properties.getSchemaInit()), newHeartbeat());
	}

	SchemaInitJobService(SchemaInitJobMapper mapper, AgentDatasourceService agentDatasourceService,
			SchemaGraphCache schemaGraphCache, DataAgentProperties.SchemaInit config, ExecutorService executor,
			ScheduledExecutorService heartbeat) {
		this.mapper = mapper;
		this.agentDatasourceService = agentDatasourceService;
		this.schemaGraphCache = schemaGraphCache;
		this.config = config;
		this.executor = executor;
		this.heartbeat = heartbeat;
	}

	/**
	 * 提交结果
	 *
	 * @param job 新建的任务，或这个数据源已有的未结束任务
	 * @param created 是否新建
	 */
	public record Submission(SchemaInitJob job, boolean created) {
	}

	private record Resync(Long agentId, List<String> tables, SchemaInitJobStatus.Trigger trigger) {
	}

	/**
	 * 提交一个数据源的同步任务。这个数据源已有未结束的任务时，返回那个任务，不重复执行；触发方式是保存选表时，记下来等它结束后再同步一次。
	 * @param agentId 发起的智能体
	 * @param datasourceId 数据源
	 * @param tables 发起的智能体选中的表（实际范围见 {@link AgentDatasourceService#initializeSchema}）
	 * @param trigger 触发方式
	 * @param mode 增量同步或全量重建
	 */
	public Submission submit(Long agentId, Integer datasourceId, List<String> tables,
			SchemaInitJobStatus.Trigger trigger, SchemaInitJobStatus.Mode mode) {
		LocalDateTime now = LocalDateTime.now();
		failStaleJobs(now);
		SchemaInitJob active = mapper.selectActive(datasourceId);
		if (active != null) {
			log.info("Schema init job {} is already active for datasource {}", active.getId(), datasourceId);
			rememberResync(trigger, agentId, datasourceId, tables);
			return new Submission(active, false);
		}
		SchemaInitJob job = SchemaInitJob.builder()
			.datasourceId(datasourceId)
			.agentId(agentId)
			.triggerType(trigger.name())
			.mode(mode.name())
			.createTime(now)
			.build();
		try {
			mapper.insert(job);
		}
		catch (DuplicateKeyException e) {
			// 另一个请求刚提交了同一个数据源的任务
			SchemaInitJob other = mapper.selectActive(datasourceId);
			if (other != null) {
				rememberResync(trigger, agentId, datasourceId, tables);
				return new Submission(other, false);
			}
			throw e;
		}
		Long jobId = job.getId();
		List<String> snapshot = List.copyOf(tables);
		try {
			executor.execute(() -> run(jobId, agentId, datasourceId, snapshot, mode));
		}
		catch (RejectedExecutionException e) {
			mapper.finish(jobId, SchemaInitJobStatus.FAILED.name(), SHUTTING_DOWN_MESSAGE, LocalDateTime.now());
			throw e;
		}
		log.info("Submitted schema init job {} for datasource {} (agent {}, trigger {}, mode {})", jobId, datasourceId,
				agentId, trigger, mode);
		return new Submission(mapper.selectById(jobId), true);
	}

	private void rememberResync(SchemaInitJobStatus.Trigger trigger, Long agentId, Integer datasourceId,
			List<String> tables) {
		if (trigger == SchemaInitJobStatus.Trigger.TABLES_SAVED || trigger == SchemaInitJobStatus.Trigger.ANNOTATION) {
			pendingResync.put(datasourceId, new Resync(agentId, List.copyOf(tables), trigger));
		}
	}

	/** 这个数据源最近一次的任务；没有时为 null。 */
	public SchemaInitJob latest(Integer datasourceId) {
		return mapper.selectLatest(datasourceId);
	}

	/** 定时检查中断的任务。启动后马上执行一次，之后每 30 秒一次。 */
	@Scheduled(fixedDelayString = "${spring.ai.alibaba.data-agent.schema-init.stale-check-ms:30000}")
	public void checkStaleJobs() {
		try {
			failStaleJobs(LocalDateTime.now());
		}
		catch (RuntimeException e) {
			log.warn("Failed to check stale schema init jobs: {}", e.getMessage());
		}
	}

	private void failStaleJobs(LocalDateTime now) {
		int failed = mapper.failStale(now.minus(config.getStaleAfter()), INTERRUPTED_MESSAGE, now);
		if (failed > 0) {
			log.warn("Marked {} stale schema init jobs as failed", failed);
		}
	}

	void run(Long jobId, Long agentId, Integer datasourceId, List<String> tables, SchemaInitJobStatus.Mode mode) {
		if (mapper.markRunning(jobId, LocalDateTime.now()) == 0) {
			log.warn("Schema init job {} is no longer pending; skipping", jobId);
			return;
		}
		JobProgress progress = new JobProgress();
		long interval = Math.max(1, config.getHeartbeatInterval().toMillis());
		ScheduledFuture<?> beat = heartbeat.scheduleWithFixedDelay(() -> writeProgress(jobId, progress), interval,
				interval, TimeUnit.MILLISECONDS);
		SchemaInitJobStatus status;
		String error = null;
		SchemaSyncService.SyncResult result = null;
		try {
			result = agentDatasourceService.initializeSchema(agentId, datasourceId, tables, mode, progress);
			status = SchemaInitJobStatus.SUCCEEDED;
			log.info("Schema init job {} succeeded for datasource {}: {}", jobId, datasourceId, result);
		}
		catch (Exception e) {
			status = SchemaInitJobStatus.FAILED;
			error = describe(e);
			log.error("Schema init job {} failed for datasource {}", jobId, datasourceId, e);
		}
		finally {
			beat.cancel(false);
			// 失败时也可能已经写入了一部分：让关联图下次重新加载
			schemaGraphCache.invalidate(datasourceId);
		}
		writeProgress(jobId, progress);
		try {
			if (result != null) {
				mapper.updateResult(jobId, result.added(), result.reembedded(), result.metaUpdated(), result.deleted());
			}
			if (mapper.finish(jobId, status.name(), error, LocalDateTime.now()) == 0) {
				log.warn("Schema init job {} had already been marked as interrupted", jobId);
			}
		}
		catch (RuntimeException e) {
			log.error("Failed to record the result of schema init job {}", jobId, e);
		}
		Resync resync = pendingResync.remove(datasourceId);
		if (resync != null) {
			try {
				submit(resync.agentId(), datasourceId, resync.tables(), resync.trigger(),
						SchemaInitJobStatus.Mode.INCREMENTAL);
			}
			catch (RuntimeException e) {
				log.warn("Failed to resubmit schema sync for datasource {}: {}", datasourceId, e.getMessage());
			}
		}
	}

	private void writeProgress(Long jobId, JobProgress progress) {
		try {
			mapper.updateProgress(jobId, progress.phase.name(), progress.tableTotal.get(), progress.tableDone.get(),
					progress.docTotal.get(), progress.docDone.get(), LocalDateTime.now());
		}
		catch (RuntimeException e) {
			// 定时任务抛出异常后不会再执行，所以这里只记日志
			log.warn("Failed to write progress of schema init job {}: {}", jobId, e.getMessage());
		}
	}

	/** 失败原因：最内层异常的类名和消息。 */
	static String describe(Throwable error) {
		Throwable root = error;
		while (root.getCause() != null && root.getCause() != root) {
			root = root.getCause();
		}
		String message = root.getMessage();
		String text = root.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
		return text.length() <= MAX_ERROR_LENGTH ? text : text.substring(0, MAX_ERROR_LENGTH);
	}

	@Override
	public void destroy() {
		executor.shutdownNow();
		heartbeat.shutdownNow();
	}

	/** 执行线程（和读表的并行线程）更新的进度，由心跳定时器写库。 */
	static final class JobProgress implements SchemaInitProgress {

		volatile SchemaInitJobStatus.Phase phase = SchemaInitJobStatus.Phase.READING;

		final AtomicInteger tableTotal = new AtomicInteger();

		final AtomicInteger tableDone = new AtomicInteger();

		final AtomicInteger docTotal = new AtomicInteger();

		final AtomicInteger docDone = new AtomicInteger();

		@Override
		public void reading(int total) {
			tableTotal.set(total);
		}

		@Override
		public void tableRead() {
			tableDone.incrementAndGet();
		}

		@Override
		public void writing(int total) {
			docTotal.set(total);
			phase = SchemaInitJobStatus.Phase.WRITING;
		}

		@Override
		public void docsWritten(int count) {
			docDone.addAndGet(count);
		}

	}

	private static ExecutorService newExecutor(DataAgentProperties.SchemaInit config) {
		int threads = Math.max(1, config.getConcurrency());
		log.info("Schema init executor initialized with {} threads", threads);
		return new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
				daemonThreads("schema-init-"));
	}

	private static ScheduledExecutorService newHeartbeat() {
		return new ScheduledThreadPoolExecutor(1, daemonThreads("schema-init-heartbeat-"));
	}

	private static ThreadFactory daemonThreads(String prefix) {
		AtomicInteger counter = new AtomicInteger(1);
		return r -> {
			Thread t = new Thread(r, prefix + counter.getAndIncrement());
			t.setDaemon(true);
			return t;
		};
	}

}
