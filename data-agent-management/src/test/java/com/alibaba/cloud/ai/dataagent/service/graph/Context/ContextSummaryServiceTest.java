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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.alibaba.cloud.ai.dataagent.entity.ChatContextSummary;
import com.alibaba.cloud.ai.dataagent.mapper.ChatContextSummaryMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.ai.chat.memory.InMemoryChatMemoryRepository;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import reactor.core.publisher.Flux;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ContextSummaryServiceTest {

	private static final String ID = "conv-1";

	@Mock
	private ChatContextSummaryMapper mapper;

	@Mock
	private LlmService llmService;

	private InMemoryChatMemoryRepository repository;

	private DataAgentProperties properties;

	private ExecutorService executor;

	private ContextSummaryService service;

	@BeforeEach
	void setUp() {
		repository = new InMemoryChatMemoryRepository();
		properties = new DataAgentProperties();
		executor = Executors.newSingleThreadExecutor();
		service = new ContextSummaryService(mapper, repository, llmService, executor, properties);
	}

	@AfterEach
	void tearDown() {
		executor.shutdownNow();
	}

	private void saveTurns(int count) {
		List<Message> messages = new ArrayList<>();
		for (int i = 1; i <= count; i++) {
			messages.add(new UserMessage("Q" + i));
			messages.add(new AssistantMessage("P" + i));
		}
		repository.saveAll(ID, messages);
	}

	private static ChatContextSummary row(String summary, int covered, int version) {
		ChatContextSummary row = new ChatContextSummary();
		row.setConversationId(ID);
		row.setSummary(summary);
		row.setCoveredTurns(covered);
		row.setVersion(version);
		return row;
	}

	private void llmReturns(String text) {
		when(llmService.callUser(anyString())).thenReturn(Flux.empty());
		when(llmService.toStringFlux(any())).thenReturn(Flux.just(text));
	}

	@Test
	void scheduleIfNeeded_withinLimit_doesNothing() {
		when(mapper.selectByConversationId(ID)).thenReturn(row("s", 5, 1));

		service.scheduleIfNeeded(ID, 20);

		verify(mapper, never()).claimLease(anyString(), anyString(), any(), any());
	}

	@Test
	void scheduleIfNeeded_overLimit_runsSummaryAsync() {
		when(mapper.selectByConversationId(ID)).thenReturn(null);

		service.scheduleIfNeeded(ID, 16);

		verify(mapper, timeout(2000)).claimLease(eq(ID), anyString(), any(), any());
	}

	@Test
	void summarize_leaseHeldElsewhere_skips() {
		when(mapper.selectByConversationId(ID)).thenReturn(row(null, 0, 0));
		when(mapper.claimLease(eq(ID), anyString(), any(), any())).thenReturn(0);

		service.summarize(ID);

		verify(llmService, never()).callUser(anyString());
		verify(mapper, never()).releaseLease(anyString(), anyString());
	}

	@Test
	void summarize_mergesOlderTurnsAndKeepsRecentFive() {
		saveTurns(16);
		when(mapper.selectByConversationId(ID)).thenReturn(row(null, 0, 3));
		when(mapper.claimLease(eq(ID), anyString(), any(), any())).thenReturn(1);
		when(mapper.updateSummary(eq(ID), anyString(), anyInt(), anyInt(), anyString(), any())).thenReturn(1);
		llmReturns(" 新摘要 ");
		ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);

		service.summarize(ID);

		verify(llmService).callUser(prompt.capture());
		assertThat(prompt.getValue()).contains("第 1 轮", "第 11 轮").doesNotContain("第 12 轮");
		verify(mapper).updateSummary(eq(ID), eq("新摘要"), eq(11), eq(3), anyString(), any());
		verify(mapper, never()).releaseLease(anyString(), anyString());
	}

	@Test
	void summarize_backlogIsCappedByBatchSize() {
		saveTurns(40);
		when(mapper.selectByConversationId(ID)).thenReturn(row("旧", 2, 1));
		when(mapper.claimLease(eq(ID), anyString(), any(), any())).thenReturn(1);
		when(mapper.updateSummary(eq(ID), anyString(), anyInt(), anyInt(), anyString(), any())).thenReturn(1);
		llmReturns("新摘要");

		service.summarize(ID);

		verify(mapper).updateSummary(eq(ID), eq("新摘要"), eq(22), eq(1), anyString(), any());
	}

	@Test
	void summarize_llmFailure_releasesLeaseWithoutWriting() {
		saveTurns(16);
		when(mapper.selectByConversationId(ID)).thenReturn(row(null, 0, 0));
		when(mapper.claimLease(eq(ID), anyString(), any(), any())).thenReturn(1);
		when(llmService.callUser(anyString())).thenThrow(new IllegalStateException("timeout"));

		service.summarize(ID);

		verify(mapper, never()).updateSummary(anyString(), anyString(), anyInt(), anyInt(), anyString(), any());
		verify(mapper).releaseLease(eq(ID), anyString());
	}

	@Test
	void summarize_versionChanged_discardsAndReleases() {
		saveTurns(16);
		when(mapper.selectByConversationId(ID)).thenReturn(row(null, 0, 0));
		when(mapper.claimLease(eq(ID), anyString(), any(), any())).thenReturn(1);
		when(mapper.updateSummary(eq(ID), anyString(), anyInt(), anyInt(), anyString(), any())).thenReturn(0);
		llmReturns("新摘要");

		service.summarize(ID);

		verify(mapper).releaseLease(eq(ID), anyString());
	}

	@Test
	void find_disabled_returnsNull() {
		properties.getContextSummary().setEnabled(false);

		assertThat(service.find(ID)).isNull();
		verify(mapper, never()).selectByConversationId(anyString());
	}

}
