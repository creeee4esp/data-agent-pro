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
package com.alibaba.cloud.ai.dataagent.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

class CachingChatModelTest {

	@TempDir
	Path dir;

	@Test
	void secondIdenticalCallIsServedFromDiskWithRecordedUsage() {
		ChatModel delegate = mock(ChatModel.class);
		ChatResponse response = new ChatResponse(
				Collections.singletonList(new Generation(new AssistantMessage("{\"tables\": [\"a\"]}"))),
				ChatResponseMetadata.builder().usage(new DefaultUsage(100, 20)).build());
		when(delegate.call(any(Prompt.class))).thenReturn(response);

		CachingChatModel first = new CachingChatModel(delegate, "m", dir);
		assertEquals("{\"tables\": [\"a\"]}", first.call(new Prompt("q")).getResult().getOutput().getText());
		// 新实例（模拟重跑）也能命中磁盘缓存
		CachingChatModel second = new CachingChatModel(delegate, "m", dir);
		assertEquals("{\"tables\": [\"a\"]}", second.call(new Prompt("q")).getResult().getOutput().getText());

		verify(delegate, times(1)).call(any(Prompt.class));
		assertEquals(1, first.getMisses());
		assertEquals(0, second.getMisses());
		assertEquals(100, second.getPromptTokens());
		assertEquals(20, second.getCompletionTokens());
		assertEquals(new BenchmarkRunInfo.ChatUsage(0, 0, 0, 100L, 20L, "incomplete"), first.usageSnapshot());
		assertEquals(new BenchmarkRunInfo.ChatUsage(1, 100, 20, null, null, "incomplete"), second.usageSnapshot());
	}

	@Test
	void missingUsageOnFreshResponseIsNotReportedAsZero() {
		var delegate = mock(ChatModel.class);
		when(delegate.call(any(Prompt.class)))
			.thenReturn(new ChatResponse(Collections.singletonList(new Generation(new AssistantMessage("ok")))));
		var model = new CachingChatModel(delegate, "m", dir);
		model.call(new Prompt("q"));
		assertEquals(new BenchmarkRunInfo.ChatUsage(0, 0, 0, null, null, "incomplete"), model.usageSnapshot());
	}

	@Test
	void cacheOnlyModeFailsOnMissWithoutCallingTheModel() {
		ChatModel delegate = mock(ChatModel.class);
		CachingChatModel model = new CachingChatModel(delegate, "m", dir, true);
		assertThrows(IllegalStateException.class, () -> model.call(new Prompt("q")));
		verify(delegate, times(0)).call(any(Prompt.class));
	}

	@Test
	void realCacheReadSeparatesReplayFromUnknownOrExplicitZero() {
		var delegate = mock(ChatModel.class);
		var prompt = new Prompt("q");
		var result = List.of(new Generation(new AssistantMessage("ok")));
		when(delegate.call(prompt)).thenReturn(new ChatResponse(result),
				new ChatResponse(result, ChatResponseMetadata.builder().usage(new DefaultUsage(0, 0)).build()));
		var a = new CachingChatModel(delegate, "m", dir, false, "provider-a|host-a", false);
		var b = new CachingChatModel(delegate, "m", dir, false, "provider-a|host-b", false);
		var c = new CachingChatModel(delegate, "m", dir, false, "provider-b|host-a", false);
		assertNotEquals(a.key(prompt), b.key(prompt));
		assertNotEquals(a.key(prompt), c.key(prompt));
		a.call(prompt);
		assertEquals(1, a.drainCacheStats().misses());
		a.call(prompt);
		var replay = a.drainCacheStats();
		assertEquals(1, replay.hits());
		assertEquals(0, replay.misses());
		assertNull(replay.input());
		assertNull(replay.output());
		b.call(prompt);
		b.call(prompt);
		assertEquals(0L, b.drainCacheStats().input());
		assertEquals(0, a.drainCacheStats().hits());
		verify(delegate, times(2)).call(prompt);
	}

	@Test
	void toolsWithDifferentSchemasAreIsolated() {
		var callback = mock(org.springframework.ai.tool.ToolCallback.class);
		when(callback.getToolMetadata()).thenReturn(org.springframework.ai.tool.metadata.ToolMetadata.builder().build());
		var options = org.springframework.ai.openai.OpenAiChatOptions.builder().toolCallbacks(callback).build();
		var prompt = new Prompt("q", options);
		var model = new CachingChatModel(mock(ChatModel.class), "chat", dir);
		var definition = org.springframework.ai.tool.definition.ToolDefinition.builder().name("probe").description("probe");
		when(callback.getToolDefinition()).thenReturn(definition.inputSchema("{\"type\":\"string\"}").build());
		String first = model.key(prompt);
		when(callback.getToolDefinition()).thenReturn(definition.inputSchema("{\"type\":\"number\"}").build());
		assertNotEquals(first, model.key(prompt));
	}

	@Test
	void samplingOptionsCannotReplayEachOther() {
		var model = new CachingChatModel(mock(ChatModel.class), "same", dir);
		var cold = org.springframework.ai.openai.OpenAiChatOptions.builder().temperature(0.0).build();
		var warm = org.springframework.ai.openai.OpenAiChatOptions.builder().temperature(0.7).build();
		assertNotEquals(model.key(new Prompt("q", cold)), model.key(new Prompt("q", warm)));
	}

	@Test
	void keyDependsOnModelAndMessages() {
		CachingChatModel a = new CachingChatModel(mock(ChatModel.class), "m1", dir);
		CachingChatModel b = new CachingChatModel(mock(ChatModel.class), "m2", dir);
		assertEquals(a.key(new Prompt("q")), a.key(new Prompt("q")));
		assertNotEquals(a.key(new Prompt("q")), a.key(new Prompt("q2")));
		assertNotEquals(a.key(new Prompt("q")), b.key(new Prompt("q")));
	}

}
