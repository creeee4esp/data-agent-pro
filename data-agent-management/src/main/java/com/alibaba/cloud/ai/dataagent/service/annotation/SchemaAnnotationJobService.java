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
package com.alibaba.cloud.ai.dataagent.service.annotation;

import com.alibaba.cloud.ai.dataagent.dto.ModelConfigDTO;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotationJob;
import com.alibaba.cloud.ai.dataagent.enums.ModelType;
import com.alibaba.cloud.ai.dataagent.mapper.SchemaAnnotationJobMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.ModelConfigDataService;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 注释生成任务（schema annotation spec 5.2）：提交后立即返回，在后台执行；一个数据源同一时间只有一个未结束的任务；心跳停止的任务判定为中断。
 */
@Slf4j
@Service
public class SchemaAnnotationJobService implements DisposableBean {

	static final String INTERRUPTED_MESSAGE = "任务中断（服务重启或进程退出），请重试";

	static final int MAX_ERROR_LENGTH = 1000;

	private final SchemaAnnotationJobMapper mapper;

	private final AnnotationPipeline pipeline;

	private final ModelConfigDataService modelConfigDataService;

	private final DataAgentProperties.Annotation config;

	private final ExecutorService executor;

	private final ScheduledExecutorService heartbeat;

	@Autowired
	public SchemaAnnotationJobService(SchemaAnnotationJobMapper mapper, AnnotationPipeline pipeline,
			ModelConfigDataService modelConfigDataService, DataAgentProperties properties) {
		this(mapper, pipeline, modelConfigDataService, properties.getAnnotation(), newExecutor(), newHeartbeat());
	}

	SchemaAnnotationJobService(SchemaAnnotationJobMapper mapper, AnnotationPipeline pipeline,
			ModelConfigDataService modelConfigDataService, DataAgentProperties.Annotation config,
			ExecutorService executor, ScheduledExecutorService heartbeat) {
		this.mapper = mapper;
		this.pipeline = pipeline;
		this.modelConfigDataService = modelConfigDataService;
		this.config = config;
		this.executor = executor;
		this.heartbeat = heartbeat;
	}

	/** 提交结果：新建的任务，或这个数据源已有的未结束任务 */
	public record Submission(SchemaAnnotationJob job, boolean created) {
	}

	public Submission submit(Integer datasourceId, String scope, List<String> tables, boolean hideComments,
			boolean autoAcceptHigh) {
		if (!List.of(SchemaAnnotationJob.SCOPE_MISSING, SchemaAnnotationJob.SCOPE_ALL, SchemaAnnotationJob.SCOPE_TABLES)
			.contains(scope)) {
			throw new IllegalArgumentException("scope 只能是 MISSING、ALL 或 TABLES");
		}
		if (SchemaAnnotationJob.SCOPE_TABLES.equals(scope) && (tables == null || tables.isEmpty())) {
			throw new IllegalArgumentException("指定的表不能为空");
		}
		LocalDateTime now = LocalDateTime.now();
		failStale(now);
		SchemaAnnotationJob active = mapper.selectActive(datasourceId);
		if (active != null) {
			return new Submission(active, false);
		}
		SchemaAnnotationJob job = SchemaAnnotationJob.builder()
			.datasourceId(datasourceId)
			.scope(scope)
			.tables(SchemaAnnotationJob.SCOPE_TABLES.equals(scope) ? json(tables) : null)
			.hideComments(hideComments)
			.autoAcceptHigh(autoAcceptHigh)
			.model(currentModel())
			.createTime(now)
			.build();
		try {
			mapper.insert(job);
		}
		catch (DuplicateKeyException e) {
			SchemaAnnotationJob other = mapper.selectActive(datasourceId);
			if (other != null) {
				return new Submission(other, false);
			}
			throw e;
		}
		Long jobId = job.getId();
		try {
			executor.execute(() -> run(jobId));
		}
		catch (RejectedExecutionException e) {
			mapper.finish(jobId, "FAILED", "服务正在关闭，未能开始生成，请重试", null, LocalDateTime.now());
			throw e;
		}
		log.info("Submitted annotation job {} for datasource {} (scope {}, hideComments {})", jobId, datasourceId,
				scope, hideComments);
		return new Submission(mapper.selectById(jobId), true);
	}

	public SchemaAnnotationJob latest(Integer datasourceId) {
		return mapper.selectLatest(datasourceId);
	}

	/** 当前对话模型的名字（显示在页面上） */
	public String currentModelName() {
		ModelConfigDTO chat = modelConfigDataService.getActiveConfigByType(ModelType.CHAT);
		return chat == null ? null : chat.getModelName();
	}

	@Scheduled(fixedDelayString = "${spring.ai.alibaba.data-agent.annotation.stale-check-ms:30000}")
	public void checkStaleJobs() {
		try {
			failStale(LocalDateTime.now());
		}
		catch (RuntimeException e) {
			log.warn("Failed to check stale annotation jobs: {}", e.getMessage());
		}
	}

	private void failStale(LocalDateTime now) {
		int failed = mapper.failStale(now.minus(config.getStaleAfter()), INTERRUPTED_MESSAGE, now);
		if (failed > 0) {
			log.warn("Marked {} stale annotation jobs as failed", failed);
		}
	}

	void run(Long jobId) {
		if (mapper.markRunning(jobId, LocalDateTime.now()) == 0) {
			return;
		}
		SchemaAnnotationJob job = mapper.selectById(jobId);
		AnnotationPipeline.Progress progress = new AnnotationPipeline.Progress();
		long interval = Math.max(1, config.getHeartbeatInterval().toMillis());
		ScheduledFuture<?> beat = heartbeat.scheduleWithFixedDelay(() -> writeProgress(jobId, progress), interval,
				interval, TimeUnit.MILLISECONDS);
		String status = "SUCCEEDED";
		String error = null;
		try {
			pipeline.run(job, progress);
			log.info("Annotation job {} finished: {} tables, {} failed, {} annotations", jobId,
					progress.tableTotal.get(), progress.tablesFailed.get(), progress.written.get());
		}
		catch (Exception e) {
			status = "FAILED";
			error = describe(e);
			log.error("Annotation job {} failed", jobId, e);
		}
		finally {
			beat.cancel(false);
		}
		writeProgress(jobId, progress);
		try {
			mapper.finish(jobId, status, error, progress.failures.isEmpty() ? null : json(progress.failures),
					LocalDateTime.now());
		}
		catch (RuntimeException e) {
			log.error("Failed to record the result of annotation job {}", jobId, e);
		}
	}

	private void writeProgress(Long jobId, AnnotationPipeline.Progress progress) {
		try {
			mapper.updateProgress(jobId, progress.phase, progress.tableTotal.get(), progress.tableDone.get(),
					progress.tablesFailed.get(), progress.written.get(), LocalDateTime.now());
		}
		catch (RuntimeException e) {
			log.warn("Failed to write progress of annotation job {}: {}", jobId, e.getMessage());
		}
	}

	private String currentModel() {
		ModelConfigDTO chat = modelConfigDataService.getActiveConfigByType(ModelType.CHAT);
		if (chat == null) {
			throw new IllegalStateException("没有启用的对话模型，无法生成注释");
		}
		return String.join("|", Objects.toString(chat.getProvider(), ""), Objects.toString(chat.getBaseUrl(), ""),
				Objects.toString(chat.getModelName(), ""));
	}

	static String describe(Throwable error) {
		Throwable root = error;
		while (root.getCause() != null && root.getCause() != root) {
			root = root.getCause();
		}
		String message = root.getMessage();
		String text = root.getClass().getSimpleName() + (message == null || message.isBlank() ? "" : ": " + message);
		return text.length() <= MAX_ERROR_LENGTH ? text : text.substring(0, MAX_ERROR_LENGTH);
	}

	private static String json(Object value) {
		try {
			return JsonUtil.getObjectMapper().writeValueAsString(value);
		}
		catch (JsonProcessingException e) {
			throw new IllegalStateException(e);
		}
	}

	@Override
	public void destroy() {
		executor.shutdownNow();
		heartbeat.shutdownNow();
	}

	/**
	 * 每个任务一个线程（任务内部自己限制并发调用模型）。不排队：排队中的任务没有心跳，等久了会被误判为中断。数据源之间互不阻塞，任务数不超过数据源数。
	 */
	private static ExecutorService newExecutor() {
		AtomicInteger counter = new AtomicInteger(1);
		return new ThreadPoolExecutor(0, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
			Thread t = new Thread(r, "schema-annotation-" + counter.getAndIncrement());
			t.setDaemon(true);
			return t;
		});
	}

	private static ScheduledExecutorService newHeartbeat() {
		return new ScheduledThreadPoolExecutor(1, r -> {
			Thread t = new Thread(r, "schema-annotation-heartbeat");
			t.setDaemon(true);
			return t;
		});
	}

}
