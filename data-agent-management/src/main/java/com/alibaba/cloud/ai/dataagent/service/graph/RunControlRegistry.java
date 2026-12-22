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

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 暂停中的图运行登记。
 * <p>
 * 本期只有内存实现 {@link InMemoryRunControlRegistry}，只支持单实例。换成 Redis /
 * 数据库实现时还要注意：暂停请求必须送到正在执行这次运行的实例才能取消 图的订阅，所以多实例部署还需要一个按 threadId 投递"暂停信号"的机制（例如 Redis
 * pub/sub），这不在本接口的范围内。
 */
public interface RunControlRegistry {

	void savePaused(PausedRun run);

	Optional<PausedRun> findPaused(String threadId);

	Optional<PausedRun> findPausedByConversation(String conversationId);

	void remove(String threadId);

	/**
	 * 删除并返回 {@code pausedAt} 早于 {@code pausedBefore} 的记录。调用方负责删除对应的 checkpoint 等资源。
	 */
	List<PausedRun> removeExpired(Instant pausedBefore);

}
