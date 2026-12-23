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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowledgeEmbeddingQueueTest {

	private KnowledgeEmbeddingQueue queue;

	@BeforeEach
	void setUp() {
		DataAgentProperties properties = new DataAgentProperties();
		properties.getKnowledgeEmbedding().setConcurrency(1);
		queue = new KnowledgeEmbeddingQueue(properties);
	}

	@AfterEach
	void tearDown() {
		queue.destroy();
	}

	@Test
	void duplicateSubmission_whileQueuedOrRunning_isIgnored() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch started = new CountDownLatch(1);
		AtomicInteger runs = new AtomicInteger();
		assertTrue(queue.submit(1, () -> {
			started.countDown();
			runs.incrementAndGet();
			await(release);
		}));
		assertTrue(started.await(2, TimeUnit.SECONDS));
		assertTrue(queue.submit(2, runs::incrementAndGet), "a different id queues normally");

		assertFalse(queue.submit(1, runs::incrementAndGet), "running id is not queued again");
		assertFalse(queue.submit(2, runs::incrementAndGet), "queued id is not queued again");
		assertTrue(queue.isQueued(1) && queue.isQueued(2));
		assertEquals(2, queue.size());

		release.countDown();
		waitUntil(() -> queue.size() == 0);
		assertEquals(2, runs.get());
		assertFalse(queue.isQueued(1));
		assertTrue(queue.submit(1, runs::incrementAndGet), "can be submitted again once finished");
	}

	@Test
	void taskFailure_stillReleasesTheId() throws Exception {
		queue.submit(7, () -> {
			throw new IllegalStateException("boom");
		});

		waitUntil(() -> !queue.isQueued(7));
		assertTrue(queue.submit(7, () -> {
		}));
	}

	@Test
	void tasksRunOnTheQueueThreadNotTheCaller() throws Exception {
		AtomicReference<String> thread = new AtomicReference<>();
		CountDownLatch done = new CountDownLatch(1);

		queue.submit(3, () -> {
			thread.set(Thread.currentThread().getName());
			done.countDown();
		});

		assertTrue(done.await(2, TimeUnit.SECONDS));
		assertNotEquals(Thread.currentThread().getName(), thread.get());
		assertTrue(thread.get().startsWith("knowledge-embedding-"), thread.get());
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(5, TimeUnit.SECONDS);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 5000;
		while (!condition.getAsBoolean()) {
			if (System.currentTimeMillis() > deadline) {
				throw new AssertionError("condition not met in time");
			}
			Thread.sleep(10);
		}
	}

}
