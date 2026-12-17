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
package com.alibaba.cloud.ai.dataagent.service.aimodelconfig;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.model.ModelOptionsUtils;

import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;

/** 按 choice 和 tool index 拼装，保留最后一个数据事件的 Usage，绝不相加。 */
final class StreamAssembly {

	private final Map<Integer, Choice> choices = new TreeMap<>();

	private final ObjectNode response = ModelOptionsUtils.OBJECT_MAPPER.createObjectNode();

	private Instant first;

	private int chunks;

	private long characters;

	private String problem;

	synchronized void accept(String data) {
		if (chunks++ == 0)
			first = Instant.now();
		if (problem != null)
			return;
		if ((characters += data.length()) > 16L * 1024 * 1024) {
			problem = "over_limit";
			return;
		}
		try {
			JsonNode frame = ModelOptionsUtils.jsonToObject(data, JsonNode.class);
			for (String key : new String[] { "id", "model", "created", "system_fingerprint" }) {
				if (frame.has(key))
					response.set(key, frame.get(key));
			}
			response.set("usage", frame.get("usage"));
			for (JsonNode entry : frame.path("choices")) {
				int index = entry.path("index").asInt(-1);
				if (index < 0) {
					problem = "missing_choice_index";
					return;
				}
				var choice = choices.computeIfAbsent(index, ignored -> new Choice());
				if (entry.hasNonNull("finish_reason"))
					choice.finish = entry.get("finish_reason").asText();
				var delta = entry.path("delta");
				choice.content.append(delta.path("content").asText(""));
				if (delta.hasNonNull("reasoning_content"))
					omittedReasoning = true;
				for (var item : delta.path("tool_calls")) {
					int pos = item.path("index").asInt(-1);
					if (pos < 0) {
						problem = "missing_tool_index";
						return;
					}
					var tool = choice.calls.computeIfAbsent(pos, ignored -> new FunctionCall());
					if (item.hasNonNull("id"))
						tool.id = item.get("id").asText();
					tool.name.append(item.at("/function/name").asText(""));
					tool.arguments.append(item.at("/function/arguments").asText(""));
				}
			}
		}
		catch (RuntimeException error) {
			problem = error.getClass().getName();
		}
	}

	private boolean omittedReasoning;

	boolean toolFinish() {
		return problem == null && finished() && choices.values().stream().anyMatch(c -> "tool_calls".equals(c.finish));
	}

	synchronized boolean finished() {
		return !choices.isEmpty() && choices.values().stream().allMatch(c -> c.finish != null);
	}

	synchronized boolean complete(boolean done) {
		return done && finished() && problem == null;
	}

	synchronized JsonNode response(Map<String, Object> output, boolean done) {
		output.put("first_chunk_time", first == null ? null : first.toString());
		output.put("chunk_count", chunks);
		output.put("done", done);
		output.put("capture_error", problem);
		if (omittedReasoning)
			response.putNull("reasoning_content");
		var list = response.putArray("choices");
		choices.forEach((index, choice) -> {
			var entry = list.addObject().put("index", index).put("finish_reason", choice.finish);
			var message = entry.putObject("message").put("role", "assistant").put("content", choice.content.toString());
			if (!choice.calls.isEmpty()) {
				var calls = message.putArray("tool_calls");
				choice.calls.forEach((i, t) -> calls.addObject()
					.put("index", i)
					.put("id", t.id)
					.put("type", "function")
					.putObject("function")
					.put("name", t.name.toString())
					.put("arguments", t.arguments.toString()));
			}
		});
		return response;
	}

	private static final class Choice {

		private String finish;

		private final StringBuilder content = new StringBuilder();

		private final Map<Integer, FunctionCall> calls = new TreeMap<>();

	}

	private static final class FunctionCall {

		private String id;

		private final StringBuilder name = new StringBuilder();

		private final StringBuilder arguments = new StringBuilder();

	}

}
