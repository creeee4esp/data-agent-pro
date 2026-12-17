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

import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.knowledge.AgentKnowledgeRetriever;
import com.alibaba.cloud.ai.dataagent.service.llm.impls.StreamLlmService;
import com.alibaba.cloud.ai.dataagent.service.nl2sql.Nl2SqlServiceImpl;
import com.alibaba.cloud.ai.dataagent.util.JsonParseUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.alibaba.cloud.ai.dataagent.service.schemalink.LinkedSchema;
import com.alibaba.cloud.ai.dataagent.service.schemalink.SchemaLinker;
import com.alibaba.cloud.ai.dataagent.service.schemalink.graph.JoinPathEnricher;
import com.alibaba.cloud.ai.dataagent.workflow.node.EvidenceRecallNode;

import java.time.Instant;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** Schema 消融仅在评测端调度。由调用者提供已核验快照且启用 模型用量计量的同一环境，不自行连接或重建索引。 */
final class SchemaAblationPilot {

	private SchemaAblationPilot() {
	}

	static BenchmarkConfig database(Map<String, String> env) {
		if (env.getOrDefault("BENCHMARK_DB_PASSWORD", "").isBlank()) {
			throw new IllegalStateException("Schema ablation requires dedicated read-only credentials");
		}
		return BenchmarkConfig.from(Map.of("benchmark.schema", "enterprise_dw_p5m0",
				"benchmark.db.user", "benchmark_ro_p5m0"), env);
	}

	record Group(String id, String linker, List<String> tools, boolean join, boolean evidence) {

		SchemaLinker select(BenchmarkEnvironment env) {
			var settings = env.getProperties().getSchemaLinking();
			settings.setCompletionTools(new ArrayList<>(tools));
			settings.getJoinGraph().setEnabled(join);
			return SchemaLinkerRegistry.create(linker, env);
		}
	}

	static List<Group> groups() {
		var tools = List.copyOf(new DataAgentProperties().getSchemaLinking().getCompletionTools());
		var groups = new ArrayList<Group>();
		// A 与 B 共用后处理，避免把 JOIN 和证据召回的差异算成 linker 的收益。
		groups.add(new Group("A", "legacy", List.of(), true, true));
		groups.add(new Group("B", "agentic", tools, true, true));
		groups.add(new Group("C_no_completion", "agentic-warm", List.of(), true, true));
		groups.add(new Group("C_no_join", "agentic", tools, false, true));
		groups.add(new Group("C_no_evidence", "agentic", tools, true, false));
		for (String tool : tools) {
			var remaining = tools.stream().filter(t -> !t.equals(tool)).toList();
			groups.add(new Group("C_no_" + tool, "agentic", remaining, true, true));
		}
		return List.copyOf(groups);
	}

	// 偶数阶 Williams 设计。m0 十题十组，各组在每一位置各一次，题内有序相邻组对各一次。
	static Map<String, List<Group>> schedule(List<BenchmarkQuestion> questions) {
		var groups = groups();
		int n = groups.size();
		if (n % 2 != 0 || questions.size() != n) {
			throw new IllegalArgumentException("Recheck m0 and group balance before running");
		}
		var schedule = new LinkedHashMap<String, List<Group>>();
		for (int i = 0; i < n; i++) {
			var order = new ArrayList<Group>();
			for (int j = 0; j < n; j++) {
				int offset = j % 2 == 0 ? -j / 2 : (j + 1) / 2;
				order.add(groups.get(Math.floorMod(i + offset, n)));
			}
			if (schedule.put(questions.get(i).getId(), List.copyOf(order)) != null) {
				throw new IllegalArgumentException("Repeated question ID");
			}
		}
		return schedule;
	}

	record Measurement(Group group, ModelComparison.Row row, Double columnRecall, Double invalidTableRate,
			Long cacheMissTokens, String completion, List<BenchmarkUsageMeter.Tool> tools) {
	}

	/** 只看原始召回的文档，排除下游补外键、精选和 JOIN 的结果。 */
	static Double columns(BenchmarkQuestion q, LinkedSchema linked) {
		if (q.getColumns().isEmpty()) {
			return null;
		}
		Set<String> found = new HashSet<>();
		for (var column : linked.getColumnDocuments()) {
			var meta = column.getMetadata();
			found.add((meta.get(DocumentMetadataConstant.TABLE_NAME) + "." + meta.get(DocumentMetadataConstant.NAME))
				.toLowerCase(Locale.ROOT));
		}
		return (double) q.getColumns().stream().map(c -> c.toLowerCase(Locale.ROOT)).filter(found::contains).count()
				/ q.getColumns().size();
	}

	/** 一次串行配对运行。初始化用量在进入此循环之前单列。 */
	static List<Measurement> run(List<BenchmarkQuestion> questions, BenchmarkEnvironment env, BenchmarkUsageMeter meter,
			ModelComparison.Arm model, Path output, JoinPathEnricher join, KnowledgeCorpusLoader corpus,
			Set<String> snapshotTables) {
		meter.requireDrained();
		var budget = env.getPilotBudget();
		if (budget == null) {
			throw new IllegalStateException("Schema ablation requires pre-send budget protection");
		}
		if (join == null || corpus == null || snapshotTables.isEmpty() || !env.getChatModel().isBypass()
				|| !BenchmarkConfig.DEEPSEEK_MODEL.equals(model.chat().id())
				|| !"qwen3-embedding:0.6b".equals(model.embedding().id())) {
			throw new IllegalArgumentException("Missing pilot dependency or client cache enabled");
		}
		// 下游不得注入另一个未受预算保护的 Chat 客户端。
		var llm = new StreamLlmService(env.getAiModelRegistry());
		var json = new JsonParseUtil(llm);
		var sql = new Nl2SqlServiceImpl(llm, json);
		var evidence = new EvidenceRecallNode(llm, env.getVectorStoreService(), json, corpus.mapper(),
				new AgentKnowledgeRetriever(env.getVectorStoreService(), env.getProperties()));
		var started = Instant.now();
		var ks = BenchmarkConfig.from(Map.of(), Map.of()).getKs();
		var plan = schedule(questions);
		Path journal;
		try {
			journal = Files.createFile(output.resolve("p5-progress.jsonl"));
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		var rows = new ArrayList<Measurement>();
		var db = env.getDatabaseUtil();
		var tables = new HashSet<String>();
		snapshotTables.forEach(t -> tables.add(t.toLowerCase(Locale.ROOT)));
		for (var q : questions) {
			for (var group : plan.get(q.getId())) {
				budget.begin(q.getId(), group.id());
				checkpoint(journal, q.getId(), group, budget, "started", List.of());
				int before = budget.attempts();
				var linker = group.select(env);
				var captured = new AtomicReference<LinkedSchema>();
				SchemaLinker measured = request -> {
					var linked = linker.link(request);
					budget.check();
					captured.set(linked);
					// 生产补全会吞掉工具协议异常并退回热启动。此时不可继续付费生成 SQL。
					checkCompletion(group, linked.getTableNames(), meter.completionStatus());
					return linked;
				};
				var result = EndToEndBenchmarkIT.runQuestion(q, measured, env, sql, db.getAgentDbConfig(null),
						db.getAgentAccessor(null), group.join ? join : null, group.evidence ? evidence : null);
				var batch = meter.drain();
				checkpoint(journal, q.getId(), group, budget, "attempts", batch.attempts().size());
				budget.check();
				if (batch.attempts().stream().filter(a -> "chat".equals(a.type())).count() != budget.attempts() - before) {
					throw new IllegalStateException("Schema ablation reservation and Chat attempt count differ at " + q.getId());
				}
				var cache = env.getChatModel().drainCacheStats();
				var linked = captured.get();
				var names = linked == null ? List.<String>of() : linked.getTableNames();
				checkpoint(journal, q.getId(), group, budget, "retrievedTables", names);
				check(group, names, batch, cache);
				Double invalid = names.isEmpty() ? null : (double) names.stream().map(t -> t.toLowerCase(Locale.ROOT))
					.filter(t -> !tables.contains(t)).count() / names.size();
				var row = ModelComparison.row(ks, started, model, q, result, batch, cache);
				var usage = row.usage();
				Long miss = usage.providerCachedInput() == null || usage.input() == null ? null
						: usage.input() - usage.providerCachedInput();
				var measurement = new Measurement(group, row, linked == null ? null : columns(q, linked), invalid, miss,
						batch.completion(), batch.tools());
				checkpoint(journal, q.getId(), group, budget, "completed", measurement);
				rows.add(measurement);
			}
		}
		return rows;
	}

	private static final ObjectMapper REPORT = new ObjectMapper();

	static void checkpoint(Path path, String id, Group group, PilotRequestBudget budget, String event, Object data) {
		try {
			var record = Map.of("question", id, "group", group.id(), "event", event, "attempts", budget.attempts(),
					"reservedUSD", budget.reserved(), "data", data);
			Files.writeString(path, REPORT.writeValueAsString(record) + "\n", StandardOpenOption.APPEND);
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	static void check(Group group, List<String> tables, BenchmarkUsageMeter.Batch batch, CachingChatModel.CacheStats cache) {
		// runQuestion 把 RuntimeException 转成失败行，因此还需在继续下一组前拦截。
		checkCompletion(group, tables, batch.completion());
		if (cache.hits() != 0
				|| batch.tools().stream().anyMatch(t -> !group.tools.contains(t.name()) || "proposed".equals(t.status()))) {
			throw new IllegalStateException("Replay or incompatible tool loop, stop pilot");
		}
		long rounds = batch.attempts().stream().filter(a -> "chat".equals(a.type()) && a.retry() == 0).count();
		if (rounds < cache.misses()) {
			throw new IllegalStateException("Missing Chat attempts, stop pilot");
		}
	}

	private static void checkCompletion(Group group, List<String> tables, String status) {
		if ("exception".equals(status) || ("agentic".equals(group.linker) && status == null && !tables.isEmpty())) {
			throw new IllegalStateException("Unobserved completion or silent fallback");
		}
	}

}
