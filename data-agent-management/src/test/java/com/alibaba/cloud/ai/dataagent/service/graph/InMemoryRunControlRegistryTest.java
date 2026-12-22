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
package com.alibaba.cloud.ai.dataagent.service.graph;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InMemoryRunControlRegistryTest {

	private final InMemoryRunControlRegistry registry = new InMemoryRunControlRegistry();

	private static PausedRun run(String threadId, String conversationId, Instant pausedAt) {
		return PausedRun.builder().threadId(threadId).conversationId(conversationId).pausedAt(pausedAt).build();
	}

	@Test
	void savePaused_canBeFoundByThreadAndConversation() {
		registry.savePaused(run("t1", "c1", Instant.parse("2026-12-22T10:00:00Z")));

		assertEquals("t1", registry.findPaused("t1").orElseThrow().getThreadId());
		assertEquals("t1", registry.findPausedByConversation("c1").orElseThrow().getThreadId());
		assertFalse(registry.findPaused("t2").isPresent());
		assertFalse(registry.findPausedByConversation("c2").isPresent());
	}

	@Test
	void remove_deletesRecord() {
		registry.savePaused(run("t1", "c1", Instant.now()));

		registry.remove("t1");

		assertFalse(registry.findPaused("t1").isPresent());
		assertFalse(registry.findPausedByConversation("c1").isPresent());
	}

	@Test
	void blankOrNullKeys_findNothing() {
		assertFalse(registry.findPaused(null).isPresent());
		assertFalse(registry.findPausedByConversation(null).isPresent());
		registry.remove(null);
	}

	@Test
	void removeExpired_returnsAndRemovesOnlyRunsPausedBeforeCutoff() {
		Instant cutoff = Instant.parse("2026-12-22T10:00:00Z");
		registry.savePaused(run("old", "c1", cutoff.minusSeconds(1)));
		registry.savePaused(run("fresh", "c2", cutoff.plusSeconds(1)));

		List<PausedRun> expired = registry.removeExpired(cutoff);

		assertEquals(List.of("old"), expired.stream().map(PausedRun::getThreadId).collect(Collectors.toList()));
		assertFalse(registry.findPaused("old").isPresent());
		assertTrue(registry.findPaused("fresh").isPresent());
	}

}
