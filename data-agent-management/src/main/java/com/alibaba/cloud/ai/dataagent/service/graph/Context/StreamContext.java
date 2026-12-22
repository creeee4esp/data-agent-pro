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
package com.alibaba.cloud.ai.dataagent.service.graph.Context;

import com.alibaba.cloud.ai.dataagent.enums.TextType;
import com.alibaba.cloud.ai.dataagent.service.graph.StepRecord;
import com.alibaba.cloud.ai.dataagent.vo.GraphNodeResponse;
import io.opentelemetry.api.trace.Span;
import lombok.Data;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.Disposable;
import reactor.core.publisher.Sinks;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 流式处理上下文，封装每个 threadId 的所有相关状态
 *
 * @author Makoto
 * @since 2025/11/28
 */
@Data
public class StreamContext {

	private String conversationId;

	private String agentId;

	private Disposable disposable;

	private Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink;

	private Span span;

	private TextType textType;

	private String finalAnswer;

	private final Map<String, Integer> nodeAttempts = new HashMap<>();

	private String activeNode;

	private String activeStepId;

	private int activeAttempt;

	private int stepSequence;

	public synchronized StepIdentity resolveStep(String nodeName) {
		if (!Objects.equals(activeNode, nodeName)) {
			activeNode = nodeName;
			activeAttempt = nodeAttempts.merge(nodeName, 1, Integer::sum);
			activeStepId = nodeName + "-" + (++stepSequence);
			steps.add(new StepRecord(activeStepId, nodeName));
		}
		return new StepIdentity(activeStepId, activeAttempt);
	}

	/** 前端时间线上的步骤，按出现顺序（回退时据此算出从哪一步开始删） */
	private final List<StepRecord> steps = new ArrayList<>();

	public synchronized List<StepRecord> copySteps() {
		return new ArrayList<>(steps);
	}

	/**
	 * 恢复暂停的运行时接上暂停前的步骤编号、各节点执行次数和步骤记录，避免 stepId 与暂停前重复。
	 * <p>
	 * {@code dropFromStepId} 及之后的步骤会被前端删掉，这里同步截断；为空时不截断。
	 */
	public synchronized void restoreSteps(int stepSequence, Map<String, Integer> nodeAttempts, List<StepRecord> steps,
			String dropFromStepId) {
		this.stepSequence = stepSequence;
		if (nodeAttempts != null) {
			this.nodeAttempts.putAll(nodeAttempts);
		}
		if (steps != null) {
			for (StepRecord step : steps) {
				if (dropFromStepId != null && dropFromStepId.equals(step.getStepId())) {
					break;
				}
				this.steps.add(step);
			}
		}
	}

	/** 暂停时取消了图的订阅，但 sink 还要发 PAUSED 事件，所以不能直接 cleanup() */
	private final AtomicBoolean runDisposed = new AtomicBoolean(false);

	/**
	 * 只取消图的订阅（暂停用），sink 保持可用。之后才设置进来的订阅会在 {@code subscribeToFlux} 里被立即取消。
	 */
	public synchronized void disposeRun() {
		runDisposed.set(true);
		Disposable localDisposable = disposable;
		if (localDisposable != null && !localDisposable.isDisposed()) {
			localDisposable.dispose();
		}
	}

	public boolean isRunDisposed() {
		return runDisposed.get();
	}

	/**
	 * 收集流式输出内容，用于 Langfuse 上报
	 */
	private final StringBuilder outputCollector = new StringBuilder();

	public void appendOutput(String chunk) {
		outputCollector.append(chunk);
	}

	public String getCollectedOutput() {
		return outputCollector.toString();
	}

	/**
	 * 标记是否已经清理，用于防止重复清理
	 */
	private final AtomicBoolean cleaned = new AtomicBoolean(false);

	/**
	 * 清理所有资源 线程安全：使用 AtomicBoolean 确保只执行一次
	 */
	public void cleanup() {
		// 使用 compareAndSet 确保只执行一次清理
		if (!cleaned.compareAndSet(false, true)) {
			return;
		}

		// 清理 Disposable
		Disposable localDisposable = disposable;
		if (localDisposable != null && !localDisposable.isDisposed()) {
			try {
				localDisposable.dispose();
			}
			catch (Exception e) {
				// 忽略清理过程中的异常
			}
		}

		// 清理 Sink
		Sinks.Many<ServerSentEvent<GraphNodeResponse>> localSink = sink;
		if (localSink != null) {
			try {
				localSink.tryEmitComplete();
			}
			catch (Exception e) {
				// 忽略清理过程中的异常
			}
		}
	}

	/**
	 * 检查是否已经清理
	 */
	public boolean isCleaned() {
		return cleaned.get();
	}

	public record StepIdentity(String stepId, int attempt) {
	}

}
