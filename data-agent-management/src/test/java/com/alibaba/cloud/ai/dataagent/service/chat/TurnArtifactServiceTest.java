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
package com.alibaba.cloud.ai.dataagent.service.chat;

import com.alibaba.cloud.ai.dataagent.enums.ArtifactKind;
import com.alibaba.cloud.ai.dataagent.mapper.ChatTurnArtifactMapper;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link TurnArtifactService} 的并发和出错路径（正常的覆盖写入见 ChatTurnArtifactMapperIntegrationTest）。
 */
class TurnArtifactServiceTest {

	private final ChatTurnArtifactMapper mapper = mock(ChatTurnArtifactMapper.class);

	private final TurnArtifactService service = new TurnArtifactService(mapper);

	@Test
	void existingRow_isUpdatedWithoutInsert() {
		when(mapper.update(any())).thenReturn(1);

		service.save("t1", ArtifactKind.PLAN, 0, Map.of("steps", 1));

		verify(mapper, never()).insert(any());
	}

	@Test
	void concurrentInsertOfTheSameRow_fallsBackToUpdate() {
		when(mapper.update(any())).thenReturn(0, 1);
		when(mapper.insert(any())).thenThrow(new DuplicateKeyException("uk_chat_turn_artifact"));

		service.save("t1", ArtifactKind.PLAN, 0, Map.of("steps", 1));

		verify(mapper).insert(any());
		verify(mapper, times(2)).update(any());
	}

	@Test
	void databaseErrors_areSwallowed() {
		when(mapper.update(any())).thenThrow(new IllegalStateException("db down"));
		when(mapper.deleteSteps(anyString())).thenThrow(new IllegalStateException("db down"));

		assertDoesNotThrow(() -> service.save("t1", ArtifactKind.PLAN, 0, Map.of("steps", 1)));
		assertDoesNotThrow(() -> service.clearSteps("t1"));
	}

}
