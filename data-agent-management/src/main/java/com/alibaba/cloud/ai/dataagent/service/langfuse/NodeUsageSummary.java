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
package com.alibaba.cloud.ai.dataagent.service.langfuse;

import io.opentelemetry.api.trace.Span;

/** 每个节点 attempt 独有。HTTP 交换、响应和节点关闭可能分别发生在不同线程。 */
public final class NodeUsageSummary {

	private static final String PREFIX = "langfuse.observation.metadata.";

	private long chat;

	private long embedding;

	private long complete;

	private long partial;

	private long unavailable;

	private Long input;

	private Long output;

	private Long total;

	public synchronized void begin(boolean isEmbedding) {
		if (isEmbedding) {
			embedding++;
		}
		else {
			chat++;
		}
	}

	public synchronized void discardPreparation(boolean isEmbedding) {
		if (isEmbedding) {
			embedding--;
		}
		else {
			chat--;
		}
	}

	public synchronized void record(String status, Integer promptTokens, Integer completionTokens, Integer totalTokens) {
		switch (status) {
			case "provider_reported" -> complete++;
			case "partial" -> partial++;
			default -> {
				unavailable++;
				return;
			}
		}
		input = add(input, promptTokens);
		output = add(output, completionTokens);
		total = add(total, totalTokens);
	}

	private static Long add(Long sum, Integer count) {
		if (count == null) {
			return sum;
		}
		return sum == null ? count.longValue() : sum + count;
	}

	// 节点结束时只快照已知字段。未结束的尝试单列，迟到的回调不能改写已导出的节点。
	synchronized void writeTo(Span node) {
		long requests = chat + embedding;
		long pending = requests - complete - partial - unavailable;
		node.setAttribute(PREFIX + "model_requests", requests);
		node.setAttribute(PREFIX + "chat_requests", chat);
		node.setAttribute(PREFIX + "embedding_requests", embedding);
		node.setAttribute(PREFIX + "usage_complete", complete);
		node.setAttribute(PREFIX + "usage_partial", partial);
		node.setAttribute(PREFIX + "usage_unavailable", unavailable);
		node.setAttribute(PREFIX + "usage_pending", pending);
		if (input != null) {
			node.setAttribute(PREFIX + "known_input_tokens", input);
		}
		if (output != null) {
			node.setAttribute(PREFIX + "known_output_tokens", output);
		}
		if (total != null) {
			node.setAttribute(PREFIX + "known_total_tokens", total);
		}
		String coverage = requests == 0 ? "no_requests" : complete == requests ? "complete"
				: complete + partial == 0 ? "unavailable" : "partial";
		node.setAttribute(PREFIX + "usage_coverage", coverage);
	}

}
