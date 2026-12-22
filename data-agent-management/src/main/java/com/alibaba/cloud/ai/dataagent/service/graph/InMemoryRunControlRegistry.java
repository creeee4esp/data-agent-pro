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

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link RunControlRegistry} 的内存实现，只适用于单实例部署；重启后暂停记录丢失（对应的运行无法再恢复）。
 */
@Component
public class InMemoryRunControlRegistry implements RunControlRegistry {

	private final Map<String, PausedRun> paused = new ConcurrentHashMap<>();

	@Override
	public void savePaused(PausedRun run) {
		paused.put(run.getThreadId(), run);
	}

	@Override
	public Optional<PausedRun> findPaused(String threadId) {
		return threadId == null ? Optional.empty() : Optional.ofNullable(paused.get(threadId));
	}

	@Override
	public Optional<PausedRun> findPausedByConversation(String conversationId) {
		if (conversationId == null) {
			return Optional.empty();
		}
		return paused.values().stream().filter(run -> conversationId.equals(run.getConversationId())).findFirst();
	}

	@Override
	public void remove(String threadId) {
		if (threadId != null) {
			paused.remove(threadId);
		}
	}

	@Override
	public List<PausedRun> removeExpired(Instant pausedBefore) {
		List<PausedRun> expired = new ArrayList<>();
		for (PausedRun run : paused.values()) {
			if (run.getPausedAt() != null && run.getPausedAt().isBefore(pausedBefore)
					&& paused.remove(run.getThreadId(), run)) {
				expired.add(run);
			}
		}
		return expired;
	}

}
