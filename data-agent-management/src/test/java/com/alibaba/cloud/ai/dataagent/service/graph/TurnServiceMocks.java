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
package com.alibaba.cloud.ai.dataagent.service.graph;

import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.enums.TurnStatus;
import com.alibaba.cloud.ai.dataagent.service.chat.TurnService;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * 图服务测试用的 {@link TurnService}：startTurn 返回一个轮次（id 为 "turn-" + threadId，turnNo 为
 * 1），其余方法什么都不做。
 */
final class TurnServiceMocks {

	private TurnServiceMocks() {
	}

	static TurnService stub() {
		TurnService turnService = mock(TurnService.class);
		lenient().when(turnService.startTurn(any(), any(), any(), any()))
			.thenAnswer(invocation -> ChatTurn.builder()
				.id("turn-" + invocation.getArgument(3))
				.sessionId(invocation.getArgument(0))
				.turnNo(1)
				.question(invocation.getArgument(2))
				.status(TurnStatus.RUNNING.name())
				.threadId(invocation.getArgument(3))
				.build());
		return turnService;
	}

}
