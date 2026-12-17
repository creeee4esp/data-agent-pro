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

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Pilot 和消融共用。独占整个运行，账本必须预先创建，缺失或损坏时拒绝请求。 */
final class PilotBudgetLedger implements AutoCloseable {

	static final BigDecimal LIMIT = new BigDecimal("4.50");

	private static final ObjectMapper JSON = new ObjectMapper();

	private final Path path;

	private final FileChannel channel;

	private final FileLock lock;

	private final ObjectNode root;

	PilotBudgetLedger(Path path) throws IOException {
		this.path = path;
		channel = FileChannel.open(path.resolveSibling(path.getFileName() + ".lock"),
				StandardOpenOption.CREATE, StandardOpenOption.WRITE);
		try {
			lock = channel.tryLock();
			if (lock == null) {
				throw new IOException("Schema ablation budget locked");
			}
			root = (ObjectNode) JSON.readTree(Files.readAllBytes(path));
			if (!root.required("requests").isArray() || !"P5-m0".equals(root.required("scope").asText())
					|| !LIMIT.equals(new BigDecimal(root.required("stopUSD").asText()))) {
				throw new IOException("Unexpected Schema ablation ledger");
			}
			total();
		}
		catch (IOException | RuntimeException e) {
			channel.close();
			throw e;
		}
	}

	int count() {
		return root.required("requests").size();
	}

	BigDecimal total() {
		BigDecimal sum = BigDecimal.ZERO;
		for (var item : root.required("requests")) {
			var cost = "settled".equals(item.required("state").asText()) ? price(item) : PilotRequestBudget.WORST;
			if (cost.compareTo(new BigDecimal(item.required("usd").asText())) != 0) {
				throw new IllegalStateException("Schema ablation ledger mismatch");
			}
			sum = sum.add(cost);
		}
		return sum;
	}

	boolean contains(String cell) {
		for (var item : root.required("requests")) {
			if (cell.equals(item.required("cell").asText())) {
				return true;
			}
		}
		return false;
	}

	private static int tokens(JsonNode usage, String field, int max) {
		var n = usage.required(field);
		if (!n.isIntegralNumber() || !n.canConvertToInt() || n.intValue() < 0 || n.intValue() > max) {
			throw new IllegalArgumentException("Invalid Schema ablation usage");
		}
		return n.intValue();
	}

	private static BigDecimal price(JsonNode usage) {
		long hit = tokens(usage, "prompt_cache_hit_tokens", PilotRequestBudget.INPUT);
		long miss = tokens(usage, "prompt_cache_miss_tokens", PilotRequestBudget.INPUT);
		long output = tokens(usage, "completion_tokens", PilotRequestBudget.OUTPUT);
		if (hit + miss != tokens(usage, "prompt_tokens", PilotRequestBudget.INPUT)
				|| hit + miss + output != tokens(usage, "total_tokens", PilotRequestBudget.TOKENS)) {
			throw new IllegalArgumentException("Inconsistent Schema ablation usage");
		}
		return BigDecimal.valueOf(6 * hit + 300 * miss + 1200 * output, 9);
	}

	ObjectNode reserve(String cell) throws IOException {
		if (!lock.isValid() || count() >= 1200 || total().add(PilotRequestBudget.WORST).compareTo(LIMIT) > 0) {
			throw new IllegalStateException("Schema ablation stop threshold or lost lock");
		}
		var entry = root.withArray("requests").addObject().put("id", UUID.randomUUID().toString())
			.put("cell", cell).put("started", Instant.now().toString()).put("state", "reserved")
			.put("usd", PilotRequestBudget.WORST.toPlainString());
		save();
		return entry;
	}

	void settle(ObjectNode entry, JsonNode usage, int status) throws IOException {
		var cost = price(usage);
		for (String key : new String[] { "prompt_cache_hit_tokens", "prompt_cache_miss_tokens", "prompt_tokens",
				"completion_tokens", "total_tokens" }) {
			entry.set(key, usage.required(key));
		}
		entry.put("usd", cost.toPlainString()).put("state", "settled").put("http", status)
			.put("finished", Instant.now().toString());
		save();
	}

	private void save() throws IOException {
		root.put("committedAndReservedUSD", total().toPlainString());
		var tmp = Files.createTempFile(path.getParent(), "budget-", ".tmp");
		try (var out = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
			var data = ByteBuffer.wrap(JSON.writeValueAsBytes(root));
			while (data.hasRemaining()) {
				out.write(data);
			}
			out.force(true);
		}
		Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
	}

	@Override
	public void close() throws IOException {
		channel.close();
	}

}
