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

import com.alibaba.cloud.ai.dataagent.properties.LocalDataPaths;

import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.schemalink.AgenticSchemaLinker;
import com.alibaba.cloud.ai.dataagent.service.schemalink.LegacySchemaLinker;
import com.alibaba.cloud.ai.dataagent.service.schemalink.LinkDiagnostics;
import com.alibaba.cloud.ai.dataagent.service.schemalink.LinkedSchema;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SchemaAblationPilotTest {

	@Test
	void originalQuestionsHaveBalancedPositionsAndPredecessors() throws Exception {
		var base = BenchmarkConfig.from(Map.of(), Map.of());
		var file = base.getQuestionsFile();
		var questions = QuestionLoader.load(file);
		var schedule = SchemaAblationPilot.schedule(questions);
		assertEquals(questions.stream().map(BenchmarkQuestion::getId).toList(), List.copyOf(schedule.keySet()));
		var positions = new HashSet<String>();
		var pairs = new HashSet<String>();
		for (var order : schedule.values()) {
			assertEquals(10, new HashSet<>(order).size());
			for (int i = 0; i < order.size(); i++) {
				assertTrue(positions.add(i + "/" + order.get(i).id()));
				if (i > 0) {
					assertTrue(pairs.add(order.get(i - 1).id() + "/" + order.get(i).id()));
				}
			}
		}
		assertEquals(100, positions.size());
		assertEquals(90, pairs.size());
		assertThrows(IllegalArgumentException.class, () -> SchemaAblationPilot.schedule(questions.subList(1, 10)));
		var json = new ObjectMapper();
		var profile = json.readValue(Path.of("src/test/resources/model-comparison-deepseek.json").toFile(),
				ModelComparisonBenchmarkIT.Plan.class);
		assertEquals(List.of("deepseek-flash"),
				profile.chat().stream().map(ModelComparisonBenchmarkIT.Profile::id).toList());
		assertEquals(List.of(base.getEmbeddingModel()),
				profile.embedding().stream().map(ModelComparisonBenchmarkIT.Profile::id).toList());
		// 仅在显式要求时导出排程，供离线核对。没有连接数据库或推理的入口。
		String selector = System.getProperty("test", "").split("#")[0];
		boolean selected = getClass() == SchemaAblationPilotTest.class || selector.equals(getClass().getSimpleName())
				|| selector.equals(getClass().getName());
		if (selected && Boolean.parseBoolean(BenchmarkConfig.option(System.getProperties(),
				"benchmark.schema-ablation.plan", "benchmark.p5.plan", "false"))) {
			Path dir = Files.createTempDirectory(
					Files.createDirectories(LocalDataPaths.root().resolve("benchmark-results/schema-ablation")),
					"PLAN-");
			var plan = Map.of("mode", "PLAN", "datasetSha256",
					ModelComparisonBenchmarkIT.hash(Files.readAllBytes(file)), "schedule", schedule, "ks", base.getKs(),
					"models", profile);
			Files.writeString(dir.resolve("schedule.json"),
					json.writerWithDefaultPrettyPrinter().writeValueAsString(plan), StandardOpenOption.CREATE_NEW);
			System.out.println("Schema ablation directory " + dir);
		}
		questions.set(1, questions.get(0));
		assertThrows(IllegalArgumentException.class, () -> SchemaAblationPilot.schedule(questions));
	}

	@Test
	void selectionUsesRegisteredFactoriesAndResetsEverySwitch() {
		var env = mock(BenchmarkEnvironment.class);
		var props = new DataAgentProperties();
		when(env.getProperties()).thenReturn(props);
		var groups = SchemaAblationPilot.groups();
		var full = groups.get(1);
		assertEquals(List.of("retrieve_schema", "describe_tables", "expand_family", "explore_schema", "verify_schema"),
				full.tools());
		for (var g : groups) {
			var linker = g.select(env);
			if (g.id().equals("A")) {
				assertInstanceOf(LegacySchemaLinker.class, linker);
			}
			else {
				assertInstanceOf(AgenticSchemaLinker.class, linker);
				assertEquals(g.id().equals("C_no_completion"),
						ReflectionTestUtils.getField(linker, "completionAgent") == null);
			}
			assertEquals(!g.id().equals("C_no_join"), props.getSchemaLinking().getJoinGraph().isEnabled());
			assertEquals(!g.id().equals("C_no_evidence"), g.evidence());
			if (g.linker().equals("agentic")) {
				var expected = full.tools().stream().filter(t -> !g.id().equals("C_no_" + t)).toList();
				assertEquals(expected, props.getSchemaLinking().getCompletionTools());
			}
		}
		full.select(env);
		assertEquals(full.tools(), props.getSchemaLinking().getCompletionTools());
	}

	@Test
	void rejectReplaySilentFallbackAndProtocolErrors() {
		var full = SchemaAblationPilot.groups().get(1);
		var missing = new BenchmarkUsageMeter.Batch(List.of(), 0);
		var cold = new CachingChatModel.CacheStats(0, 0, 0, 0L, 0L);
		var hit = new CachingChatModel.CacheStats(1, 0, 0, 1L, 1L);
		assertThrows(IllegalStateException.class, () -> SchemaAblationPilot.check(full, List.of(), missing, hit));
		assertThrows(IllegalStateException.class,
				() -> SchemaAblationPilot.check(full, List.of("orders"), missing, cold));
		var failed = new BenchmarkUsageMeter.Batch(List.of(), 0, List.of(), "exception");
		assertThrows(IllegalStateException.class, () -> SchemaAblationPilot.check(full, List.of(), failed, cold));
		var unmetered = new CachingChatModel.CacheStats(0, 1, 0, 0L, 0L);
		assertThrows(IllegalStateException.class, () -> SchemaAblationPilot.check(full, List.of(), missing, unmetered));
	}

	@Test
	void initializationMustBeDrainedBeforeFirstQuestion() {
		var meter = new BenchmarkUsageMeter();
		try {
			meter.tracer().spanBuilder("model.embedding").startSpan().end();
			// 在接触任何评测依赖之前拒绝，且保留尚未单列的初始化数据。
			var error = assertThrows(IllegalStateException.class, () -> SchemaAblationPilot.run(List.of(),
					mock(BenchmarkEnvironment.class), meter, null, null, null, null, java.util.Set.of()));
			assertEquals("Separate indexing from question usage before starting", error.getMessage());
			assertEquals(1, meter.drain().attempts().size());
		}
		finally {
			meter.shutdownMeter();
		}
	}

	@Test
	void columnRecallUsesQualifiedNamesAndMissingGoldStaysUnknown() {
		var q = new BenchmarkQuestion();
		var doc = new Document("id", Map.of("tableName", "orders", "name", "id"));
		var linked = new LinkedSchema(List.of(), List.of(doc, doc), new LinkDiagnostics("legacy", 1));
		assertNull(SchemaAblationPilot.columns(q, linked));
		q.setColumns(List.of("ORDERS.id", "users.id"));
		assertEquals(0.5, SchemaAblationPilot.columns(q, linked));
	}

}
