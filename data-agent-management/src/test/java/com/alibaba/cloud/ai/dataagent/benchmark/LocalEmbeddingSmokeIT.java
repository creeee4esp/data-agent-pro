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

import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 显式本地验收，只发一条合成文本，不初始化数据库或外部索引。 */
class LocalEmbeddingSmokeIT {

	@Test
	void localEmbedding() {
		var config = BenchmarkConfig.from(Map.of(), Map.of());
		assertEquals("http://localhost:11434", config.getEmbeddingBaseUrl());
		assertEquals("qwen3-embedding:0.6b", config.getEmbeddingModel());
		var meter = new BenchmarkUsageMeter();
		try (var env = new BenchmarkEnvironment(config, meter, "")) {
			var vector = env.getEmbeddingModel().embed("P5 synthetic order count");
			assertEquals(1024, vector.length);
			double norm = 0;
			for (float v : vector) {
				norm += v * v;
			}
			assertTrue(Double.isFinite(norm) && norm > 0);
			var calls = meter.drain().attempts();
			assertEquals(1, calls.size());
			assertEquals("embedding", calls.get(0).type());
			assertEquals("success", calls.get(0).status());
		}
		finally {
			meter.shutdownMeter();
		}
	}

}
