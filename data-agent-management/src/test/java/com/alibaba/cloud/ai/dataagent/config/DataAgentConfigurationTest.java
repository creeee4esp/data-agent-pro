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
package com.alibaba.cloud.ai.dataagent.config;

import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.file.FileStorageServiceFactory;
import com.alibaba.cloud.ai.dataagent.service.knowledge.AgentKnowledgeResourceCleanerTask;
import com.alibaba.cloud.ai.dataagent.service.knowledge.AgentKnowledgeResourceManager;
import com.alibaba.cloud.ai.dataagent.mapper.AgentKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.service.langfuse.LangfuseService;
import com.alibaba.cloud.ai.dataagent.service.langfuse.NodeTracingLifecycleListener;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.HUMAN_FEEDBACK_NODE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DataAgentConfigurationTest {

	private static final ContextKey<String> TASK = ContextKey.named("test-task");

	@ParameterizedTest
	@CsvSource({ "false,true", "true,false", "true,true" })
	void onlyEnabledAgentViewPropagatesAndCallerRunsRestoresSubmitter(boolean enabled, boolean langfuse)
			throws Exception {
		var configuration = new DataAgentConfiguration();
		var properties = new DataAgentProperties();
		properties.getModelObservability().setEnabled(enabled);
		var telemetry = new OpenTelemetryConfig();
		telemetry.setEnabled(langfuse);
		var background = configuration.dbOperationExecutor(properties, telemetry);
		var agent = configuration.agentTaskExecutor(properties, telemetry);
		var raw = (ThreadPoolExecutor) ReflectionTestUtils.getField(configuration, "dbOperationExecutor");
		var release = new CountDownLatch(1);
		try (Scope ignored = Context.current().with(TASK, "node").makeCurrent()) {
			if (!enabled || !langfuse) {
				assertThat(agent).isSameAs(raw);
				assertThat(background).isSameAs(raw);
			}
			assertThat(agent.submit(() -> Context.current().get(TASK)).get(5, TimeUnit.SECONDS))
				.isEqualTo(enabled && langfuse ? "node" : null);
			assertThat(background.submit(() -> Context.current().get(TASK)).get(5, TimeUnit.SECONDS)).isNull();
			// 填满真实队列触发 CallerRuns，后台任务应隔离，返回后调用者仍拥有原来的上下文。
			assertThat(raw.getRejectedExecutionHandler()).isInstanceOf(ThreadPoolExecutor.CallerRunsPolicy.class);
			var started = new CountDownLatch(raw.getMaximumPoolSize());
			for (int i = 0; i < raw.getMaximumPoolSize(); i++) {
				raw.submit(() -> {
					started.countDown();
					return release.await(10, TimeUnit.SECONDS);
				});
			}
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			int capacity = raw.getQueue().remainingCapacity();
			for (int i = 0; i < capacity; i++) {
				raw.submit(() -> 1);
			}
			assertThat(background.submit(Thread::currentThread).get(5, TimeUnit.SECONDS))
				.isSameAs(Thread.currentThread());
			assertThat(background.submit(() -> Context.current().get(TASK)).get(5, TimeUnit.SECONDS))
				.isEqualTo(enabled && langfuse ? null : "node");
			assertThat(Context.current().get(TASK)).isEqualTo("node");
		}
		finally {
			release.countDown();
			configuration.destroy();
		}
		assertThat(agent.isShutdown()).isTrue();
		assertThat(background.isShutdown()).isTrue();
	}

	@Test
	@Timeout(15)
	void executorRestoresWorkerAndPreservesFailuresCancellationAndRejection() throws Exception {
		// 工作线程自带上下文，任务结束必须恢复它，不能只清空 ThreadLocal。
		var worker = Context.root().with(TASK, "worker");
		var raw = Executors.newSingleThreadExecutor(r -> new Thread(worker.wrap(r)));
		var configuration = new DataAgentConfiguration();
		ReflectionTestUtils.setField(configuration, "dbOperationExecutor", raw);
		var properties = new DataAgentProperties();
		properties.getModelObservability().setEnabled(true);
		var pool = configuration.agentTaskExecutor(properties, new OpenTelemetryConfig());
		var failure = new IllegalArgumentException("original");
		var release = new CountDownLatch(1);
		try (Scope ignored = Context.current().with(TASK, "node").makeCurrent()) {
			var ran = new CompletableFuture<String>();
			pool.execute(() -> ran.complete(Context.current().get(TASK)));
			assertThat(ran.get()).isEqualTo("node");
			Runnable task = () -> assertThat(Context.current().get(TASK)).isEqualTo("node");
			assertThat(pool.submit(task).get()).isNull();
			assertThat(pool.submit(task, 42).get()).isEqualTo(42);
			assertThat(pool.submit(() -> Context.current().get(TASK)).get()).isEqualTo("node");
			Runnable broken = () -> {
				task.run();
				throw failure;
			};
			var runnable = pool.submit(broken);
			assertThat(assertThrows(ExecutionException.class, runnable::get).getCause()).isSameAs(failure);
			var callable = pool.submit(() -> {
				task.run();
				throw failure;
			});
			assertThat(assertThrows(ExecutionException.class, callable::get).getCause()).isSameAs(failure);
			var future = CompletableFuture.runAsync(broken, pool);
			assertThat(assertThrows(CompletionException.class, future::join).getCause()).isSameAs(failure);
			assertThat(raw.submit(() -> Context.current().get(TASK)).get()).isEqualTo("worker");
			var started = new CountDownLatch(1);
			var running = pool.submit(() -> {
				task.run();
				started.countDown();
				release.await();
				return 1;
			});
			assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
			var executed = new AtomicBoolean();
			var queued = pool.submit(() -> executed.set(true));
			assertThat(queued.cancel(false)).isTrue();
			assertThat(running.cancel(true)).isTrue();
			assertThrows(CancellationException.class, running::get);
			assertThrows(CancellationException.class, queued::get);
			assertThat(raw.submit(() -> Context.current().get(TASK)).get()).isEqualTo("worker");
			assertThat(executed).isFalse();
			pool.shutdown();
			assertThrows(RejectedExecutionException.class, () -> pool.submit(task));
			assertThat(Context.current().get(TASK)).isEqualTo("node");
		}
		finally {
			release.countDown();
			raw.shutdownNow();
		}
	}

	@Test
	void independentSchedulingDoesNotCaptureRegistrationContext() throws Exception {
		// 生产调度器不经过图内执行器。用真实清理入口检查一次性及连续两次调度。
		var scheduler = Executors.newSingleThreadScheduledExecutor();
		var seen = new LinkedBlockingQueue<Context>();
		var mapper = mock(AgentKnowledgeMapper.class);
		when(mapper.selectDirtyRecords(any(), eq(100))).thenAnswer(invocation -> {
			seen.add(Context.current());
			return List.of();
		});
		var cleanup = new AgentKnowledgeResourceCleanerTask(mapper, mock(AgentKnowledgeResourceManager.class));
		try (Scope ignored = Context.current().with(TASK, "registration").makeCurrent()) {
			scheduler.schedule(cleanup::cleanupZombieResources, 0, TimeUnit.MILLISECONDS).get(5, TimeUnit.SECONDS);
			var repeated = scheduler.scheduleWithFixedDelay(cleanup::cleanupZombieResources, 0, 10,
					TimeUnit.MILLISECONDS);
			for (int i = 0; i < 3; i++) {
				assertThat(seen.poll(5, TimeUnit.SECONDS)).isSameAs(Context.root());
			}
			repeated.cancel(false);
			assertThat(Context.current().get(TASK)).isEqualTo("registration");
		}
		finally {
			scheduler.shutdownNow();
		}
	}

	@Test
	void fileStorageServiceFactory_isPlainSelectorInsteadOfSpringFactoryBean() {
		assertThat(FactoryBean.class.isAssignableFrom(FileStorageServiceFactory.class)).isFalse();
	}

	@Test
	void nl2sqlGraphCompileConfig_usesProvidedFrameworkSaver() throws Exception {
		DataAgentConfiguration configuration = new DataAgentConfiguration();
		BaseCheckpointSaver configuredSaver = configuration.memoryCheckpointSaver();
		CompileConfig compileConfig = configuration.nl2sqlGraphCompileConfig(configuredSaver,
				new NodeTracingLifecycleListener(mock(Tracer.class), mock(LangfuseService.class)));
		BaseCheckpointSaver checkpointSaver = compileConfig.checkpointSaver().orElseThrow();
		RunnableConfig runnableConfig = RunnableConfig.builder().threadId("chat-session-1").build();
		Checkpoint checkpoint = Checkpoint.builder()
			.id(UUID.randomUUID().toString())
			.nodeId("planner")
			.nextNodeId(HUMAN_FEEDBACK_NODE)
			.state(Map.of("question", "analyse orders"))
			.build();

		checkpointSaver.put(runnableConfig, checkpoint);

		assertThat(checkpointSaver).isInstanceOf(MemorySaver.class);
		assertThat(compileConfig.interruptsBefore()).contains(HUMAN_FEEDBACK_NODE);
		assertThat(checkpointSaver.get(runnableConfig)).isPresent();
		checkpointSaver.release(runnableConfig);
		assertThat(checkpointSaver.get(runnableConfig)).isEmpty();
	}

}
