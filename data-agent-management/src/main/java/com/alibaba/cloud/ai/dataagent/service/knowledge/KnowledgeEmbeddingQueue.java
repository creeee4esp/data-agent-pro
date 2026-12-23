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
package com.alibaba.cloud.ai.dataagent.service.knowledge;

import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 智能体知识向量化的专用队列。
 * <ul>
 * <li>单独的线程池，不和对话、检索共用 dbOperationExecutor；</li>
 * <li>队列不设上限（任务只是一个知识 id），排满时也不会在提交方线程上执行，上传接口和定时任务都不会被拖住；</li>
 * <li>同一条知识排队或执行中时再次提交会被忽略，避免重复向量化。</li>
 * </ul>
 * 只在本进程内去重；多实例部署时由数据库状态和恢复任务的时间条件兜底。
 */
@Slf4j
@Component
public class KnowledgeEmbeddingQueue implements DisposableBean {

	private final ExecutorService executor;

	private final Set<Integer> inFlight = ConcurrentHashMap.newKeySet();

	public KnowledgeEmbeddingQueue(DataAgentProperties properties) {
		int threads = Math.max(1, properties.getKnowledgeEmbedding().getConcurrency());
		AtomicInteger counter = new AtomicInteger(1);
		this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
				r -> {
					Thread t = new Thread(r, "knowledge-embedding-" + counter.getAndIncrement());
					t.setDaemon(true);
					return t;
				});
		log.info("Knowledge embedding queue initialized with {} threads", threads);
	}

	/**
	 * 提交一条知识的向量化任务。
	 * @return 是否真的提交了；这条知识已在排队或执行中时返回 false
	 */
	public boolean submit(Integer knowledgeId, Runnable task) {
		if (knowledgeId == null || !inFlight.add(knowledgeId)) {
			log.info("Knowledge {} is already queued for embedding; ignoring duplicate request", knowledgeId);
			return false;
		}
		try {
			executor.execute(() -> {
				try {
					task.run();
				}
				finally {
					inFlight.remove(knowledgeId);
				}
			});
			return true;
		}
		catch (RuntimeException e) {
			inFlight.remove(knowledgeId);
			throw e;
		}
	}

	/** 这条知识是否在本进程里排队或执行中。 */
	public boolean isQueued(Integer knowledgeId) {
		return knowledgeId != null && inFlight.contains(knowledgeId);
	}

	/** 排队加执行中的数量。 */
	public int size() {
		return inFlight.size();
	}

	@Override
	public void destroy() {
		executor.shutdownNow();
	}

}
