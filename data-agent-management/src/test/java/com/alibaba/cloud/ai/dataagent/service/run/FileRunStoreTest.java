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
package com.alibaba.cloud.ai.dataagent.service.run;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class FileRunStoreTest {

	@TempDir
	Path path;

	// 真实图中纯文本 Schema 文档没有省略媒体，不能把每个后续节点都判为不完整。
	@Test
	void textDocumentHasNoMissingMedia() throws IOException {
		var store = new FileRunStore(path);
		var id = UUID.randomUUID();
		var doc = new org.springframework.ai.document.Document("sales", Map.of("tableName", "sales"));
		var ref = store.save(id, doc);
		assertEquals(RunStore.Capture.COMPLETE, ref.status());
		var value = new ObjectMapper().readTree(store.load(id, ref));
		assertEquals("sales", value.path("text").asText());
		assertEquals("sales", value.at("/metadata/tableName").asText());
	}

	@Test
	void reloadTypedPayloadAndDetectTampering() throws IOException {
		var run = UUID.randomUUID();
		var store = new FileRunStore(path);
		String text = "中文\n".repeat(10000);
		// 超长正文独立保存，空值和数组不应变成字符串。
		var input = Map.of("items", Arrays.asList(null, 0, true, List.of(), Map.of("long", text)));
		var ref = store.save(run, input);
		assertEquals(RunStore.Capture.COMPLETE, ref.status());
		var reopened = new FileRunStore(path);
		var bytes = reopened.load(run, ref);
		assertEquals(bytes.length, ref.bytes());
		var mapper = new ObjectMapper();
		assertEquals(mapper.valueToTree(input), mapper.readTree(bytes));
		Files.write(path.resolve(run.toString()).resolve(ref.id() + ".json"), new byte[bytes.length]);
		assertThrows(IOException.class, () -> reopened.load(run, ref));
	}

	@Test
	void redactNestedSecretsAndReportUnsupportedValues() throws IOException {
		var store = new FileRunStore(path);
		var run = UUID.randomUUID();
		var ref = store.save(run, Map.of("items", List.of(Map.of("API_Key", "forbidden", "reasoning_content",
				"forbidden", "query", "password=forbidden", "public", 12))));
		assertEquals(RunStore.Capture.REDACTED, ref.status());
		var json = new ObjectMapper().readTree(store.load(run, ref));
		assertFalse(json.toString().contains("forbidden"));
		assertEquals(12, json.at("/items/0/public").intValue());
		assertEquals(RunStore.Capture.PARTIAL, store.save(run, new Object()).status());
	}

	@Test
	void sensitiveSqlColumnAndNestedEncodedArgumentsNeverAppearInPayload() throws IOException {
		var store = new FileRunStore(path);
		UUID id = UUID.randomUUID();
		var ref = store.save(id,
				Map.of("rows", "成功，前 1 行：\nid | password | mobile\n1 | private-value | 000", "arguments",
						"{\"inner\":\"{\\\"api_key\\\":\\\"private-value\\\"}\"}", "reply",
						"{\"access_token\":\"private-value\"}", "columns", Map.of("AUTHORIZATION", "private-value")));
		assertEquals(RunStore.Capture.REDACTED, ref.status());
		assertFalse(new String(store.load(id, ref), java.nio.charset.StandardCharsets.UTF_8).contains("private-value"));
	}

}
