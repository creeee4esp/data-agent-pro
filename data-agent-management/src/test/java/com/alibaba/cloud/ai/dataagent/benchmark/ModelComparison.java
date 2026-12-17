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
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;

import com.alibaba.cloud.ai.dataagent.benchmark.BenchmarkUsageMeter.Attempt;
import com.alibaba.cloud.ai.dataagent.benchmark.BenchmarkUsageMeter.Batch;

/** 仅处理同一个冻结题集上的单因素实验。金额单位为同一币种，每百万 Token。 */
final class ModelComparison {

	record Price(String version, String effective, String source, BigDecimal input, BigDecimal output,
			BigDecimal cachedInput, BigDecimal embedding) {

		BigDecimal estimate(Attempt a, Instant at) {
			if (version == null || version.isBlank() || source == null || !source.startsWith("https://")
					|| effective == null || Instant.parse(effective).isAfter(at) || a.input() == null) {
				return null;
			}
			if ("embedding".equals(a.type())) {
				return charge(embedding, a.input());
			}
			if (a.output() == null || input == null || output == null || input.signum() < 0 || output.signum() < 0) {
				return null;
			}
			BigDecimal amount = charge(output, a.output());
			if (cachedInput == null || cachedInput.compareTo(input) == 0) {
				return amount.add(charge(input, a.input()));
			}
			Long hit = a.cachedInput();
			if (hit == null || hit < 0 || hit > a.input() || cachedInput.signum() < 0) {
				return null;
			}
			return amount.add(charge(input, a.input() - hit)).add(charge(cachedInput, hit));
		}

		private static BigDecimal charge(BigDecimal rate, long tokens) {
			return rate == null || rate.signum() < 0 ? null
					: rate.multiply(BigDecimal.valueOf(tokens)).movePointLeft(6);
		}
	}

	record Model(String provider, String id, String endpointHash, Price price) {
	}

	record Arm(Model chat, Model embedding) {
	}

	record Manifest(String axis, String mode, String currency, String datasetHash, String configHash,
			String snapshotHash, String promptHash, String toolHash, List<Integer> ks, List<String> ids, List<Arm> arms,
			Instant started) {

		Manifest {
			ks = List.copyOf(ks);
			ids = List.copyOf(ids);
			arms = List.copyOf(arms);
			if (!List.of("chat", "embedding").contains(axis) || arms.size() < 2 || ids.isEmpty()
					|| new HashSet<>(ids).size() != ids.size() || ks.isEmpty() || ks.stream().anyMatch(k -> k < 1)) {
				throw new IllegalArgumentException("Invalid comparison cohort");
			}
			var seen = new HashSet<List<String>>();
			for (var arm : arms) {
				boolean chat = axis.equals("chat");
				var model = chat ? arm.chat : arm.embedding;
				if (!(chat ? arm.embedding.equals(arms.get(0).embedding) : arm.chat.equals(arms.get(0).chat))
						|| !seen.add(List.of(model.provider, model.id, model.endpointHash))) {
					throw new IllegalArgumentException("Change exactly one model per comparison");
				}
			}
		}
	}

	record Latency(double meanMs, double p50Ms, double p95Ms) {

		static Latency of(List<Long> ns) {
			return ns.isEmpty() ? null
					: new Latency(ns.stream().mapToLong(Long::longValue).average().orElseThrow() / 1e6,
							RecallMetrics.percentile(ns, 50) / 1e6, RecallMetrics.percentile(ns, 95) / 1e6);
		}
	}

	record Usage(Long input, Long output, Long total, Long embeddingInput, Long embeddingTotal,
			Long providerCachedInput, long unavailable, long partial, BigDecimal chatCost, BigDecimal embeddingCost,
			BigDecimal cost, String costStatus) {
	}

	private static Long tokens(List<Attempt> calls, Function<Attempt, Long> field) {
		long sum = 0;
		for (var a : calls) {
			Long n = field.apply(a);
			if (n == null) {
				return null;
			}
			sum += n;
		}
		return sum;
	}

	private static BigDecimal cost(List<Attempt> calls, Model model, Instant at) {
		BigDecimal total = BigDecimal.ZERO;
		for (var call : calls) {
			if (model.price == null || !model.id.equals(call.model())) {
				return null;
			}
			BigDecimal amount = model.price.estimate(call, at);
			if (amount == null) {
				return null;
			}
			total = total.add(amount);
		}
		return total;
	}

	static Usage usage(List<Attempt> calls, Arm arm, Instant at) {
		var chat = calls.stream().filter(a -> "chat".equals(a.type())).toList();
		var embeddings = calls.stream().filter(a -> "embedding".equals(a.type())).toList();
		if (chat.size() + embeddings.size() != calls.size()
				|| calls.stream().map(Attempt::id).distinct().count() != calls.size()) {
			throw new IllegalArgumentException("Unknown or repeated model attempt");
		}
		var c = cost(chat, arm.chat, at);
		var e = cost(embeddings, arm.embedding, at);
		var total = c == null || e == null ? null : c.add(e);
		return new Usage(tokens(chat, Attempt::input), tokens(chat, Attempt::output), tokens(calls, Attempt::total),
				tokens(embeddings, Attempt::input), tokens(embeddings, Attempt::total),
				tokens(chat, Attempt::cachedInput), calls.stream().filter(a -> "unavailable".equals(a.usage())).count(),
				calls.stream().filter(a -> "partial".equals(a.usage())).count(), c, e, total,
				total == null ? "unavailable" : calls.isEmpty() ? "no_requests" : "estimated");
	}

	record Row(String id, boolean ex, boolean exStrict, boolean exApprox, String failureStage, boolean taskFailed,
			boolean sqlFailed, boolean wrongResult, Map<Integer, Double> recall, Map<Integer, Boolean> fullHit,
			long taskNs, long retrievalNs, long modelCalls, long chatRounds, long httpAttempts, long retries,
			long toolExecutions, CachingChatModel.CacheStats replayed_usage, Usage usage, List<Attempt> attempts) {
	}

	static Row row(Manifest m, Arm arm, BenchmarkQuestion q, Map<String, Object> result, Batch batch,
			CachingChatModel.CacheStats cache) {
		return row(m.ks, m.started, arm, q, result, batch, cache);
	}

	// 单模型算法对照复用同一计量口径，不构造虚假的第二个模型。
	@SuppressWarnings("unchecked")
	static Row row(List<Integer> ks, Instant started, Arm arm, BenchmarkQuestion q, Map<String, Object> result,
			Batch batch, CachingChatModel.CacheStats cache) {
		var tables = (List<String>) result.getOrDefault("rankedTables", List.of());
		var recall = new TreeMap<Integer, Double>();
		var hit = new TreeMap<Integer, Boolean>();
		for (int k : ks) {
			recall.put(k, RecallMetrics.tableRecallAtK(tables, q.getAcceptableTableSets(), k));
			hit.put(k, RecallMetrics.fullHitAtK(tables, q.getAcceptableTableSets(), k));
		}
		boolean ex = Boolean.TRUE.equals(result.get("ex"));
		if (Boolean.TRUE.equals(result.get("referenceUnavailable"))) {
			throw new IllegalStateException("No usable reference result for " + q.getId());
		}
		boolean rejected = Boolean.TRUE.equals(result.get("sqlRejected"));
		boolean sql = result.get("execError") != null && !rejected;
		boolean failed = result.get("execError") != null || result.containsKey("exception");
		var calls = batch.attempts();
		long rounds = calls.stream().filter(a -> a.retry() == 0 && "chat".equals(a.type())).count();
		long retries = calls.stream().filter(a -> a.retry() > 0).count();
		long embeddingCalls = calls.size() - rounds - retries;
		return new Row(q.getId(), ex, Boolean.TRUE.equals(result.get("exStrict")),
				Boolean.TRUE.equals(result.get("exApprox")),
				rejected && !result.containsKey("exception") ? "sqlRejected" : (String) result.get("failStage"), failed,
				sql, !ex && !failed, recall, hit, (long) result.get("taskNanos"), (long) result.get("retrievalNanos"),
				cache.misses() + embeddingCalls, rounds, calls.size(), retries, batch.toolExecutions(), cache,
				usage(calls, arm, started), calls);
	}

	record Summary(double ex, double exStrict, double exApprox, Map<Integer, Double> recall,
			Map<Integer, Double> fullHit, Map<String, Integer> failures, double taskFailureRate, double sqlFailureRate,
			double wrongResultRate, Double requestFailureRate, Double missingUsageRate, long logicalCalls,
			long chatRounds, long httpAttempts, long retries, long toolExecutions, long hits, long misses, Usage usage,
			BigDecimal averageCost, BigDecimal successfulTaskAverageCost, BigDecimal costPerCorrectEx, Latency request,
			Latency task, Latency retrieval, Latency replayPerHitQuestion) {
	}

	private static double rate(List<Row> rows, Predicate<Row> test) {
		return (double) rows.stream().filter(test).count() / rows.size();
	}

	private static BigDecimal divide(BigDecimal amount, long count) {
		return amount == null || count == 0 ? null : amount.divide(BigDecimal.valueOf(count), 12, RoundingMode.HALF_UP);
	}

	static Summary summarize(Manifest m, Arm arm, List<Row> rows) {
		return summarize(m.ids, m.ks, m.started, arm, rows);
	}

	static Summary summarize(List<String> ids, List<Integer> ks, Instant started, Arm arm, List<Row> rows) {
		if (!rows.stream().map(Row::id).toList().equals(ids)) {
			throw new IllegalArgumentException("Unpaired or reordered questions");
		}
		var recall = new TreeMap<Integer, Double>();
		var hit = new TreeMap<Integer, Double>();
		for (int k : ks) {
			recall.put(k, rows.stream().mapToDouble(r -> r.recall.get(k)).average().orElseThrow());
			hit.put(k, rate(rows, r -> r.fullHit.get(k)));
		}
		var stages = new TreeMap<String, Integer>();
		rows.stream().map(Row::failureStage).filter(Objects::nonNull).forEach(s -> stages.merge(s, 1, Integer::sum));
		var calls = rows.stream().flatMap(r -> r.attempts.stream()).toList();
		var u = usage(calls, arm, started);
		var ok = rows.stream().filter(r -> !r.taskFailed).toList();
		var okCost = usage(ok.stream().flatMap(r -> r.attempts.stream()).toList(), arm, started).cost;
		return new Summary(rate(rows, Row::ex), rate(rows, Row::exStrict), rate(rows, Row::exApprox), recall, hit,
				stages, rate(rows, Row::taskFailed), rate(rows, Row::sqlFailed), rate(rows, Row::wrongResult),
				calls.isEmpty() ? null
						: (double) calls.stream().filter(a -> !"success".equals(a.status())).count() / calls.size(),
				calls.isEmpty() ? null : (double) (u.unavailable + u.partial) / calls.size(),
				rows.stream().mapToLong(Row::modelCalls).sum(), rows.stream().mapToLong(Row::chatRounds).sum(),
				calls.size(), rows.stream().mapToLong(Row::retries).sum(),
				rows.stream().mapToLong(Row::toolExecutions).sum(),
				rows.stream().mapToLong(r -> r.replayed_usage.hits()).sum(),
				rows.stream().mapToLong(r -> r.replayed_usage.misses()).sum(), u, divide(u.cost, rows.size()),
				divide(okCost, ok.size()), divide(u.cost, rows.stream().filter(Row::ex).count()),
				Latency.of(calls.stream().map(Attempt::nanos).toList()),
				Latency.of(rows.stream().map(Row::taskNs).toList()),
				Latency.of(rows.stream().map(Row::retrievalNs).toList()),
				Latency.of(rows.stream()
					.filter(r -> r.replayed_usage.hits() > 0)
					.map(r -> r.replayed_usage.replayNanos())
					.toList()));
	}

	record Result(Arm arm, Summary summary, double deltaEx, BigDecimal deltaCost, List<Row> questions) {
	}

	record Setup(Usage usage, List<Attempt> requests, long initMillis, int tables) {
	}

	private final Manifest manifest;

	private final List<Result> results = new ArrayList<>();

	ModelComparison(Manifest manifest) {
		this.manifest = manifest;
	}

	void add(Arm arm, List<Row> rows) {
		if (!manifest.arms.get(results.size()).equals(arm)) {
			throw new IllegalArgumentException("Unexpected model");
		}
		Summary s = summarize(manifest, arm, rows);
		Summary base = results.isEmpty() ? s : results.get(0).summary;
		BigDecimal delta = s.usage.cost == null || base.usage.cost == null ? null
				: s.usage.cost.subtract(base.usage.cost);
		results.add(new Result(arm, s, s.ex - base.ex, delta, List.copyOf(rows)));
	}

	private String name(Result r) {
		Model model = manifest.axis.equals("chat") ? r.arm.chat : r.arm.embedding;
		return model.provider + "/" + model.id + " [" + (results.indexOf(r) + 1) + "]";
	}

	private String winners(Function<Summary, ? extends Number> metric, boolean max) {
		var values = results.stream().map(r -> metric.apply(r.summary)).toList();
		if (values.stream().anyMatch(Objects::isNull) || results.stream().anyMatch(r -> r.summary.hits > 0)) {
			return "unavailable";
		}
		var order = Comparator.comparing((Result r) -> new BigDecimal(metric.apply(r.summary).toString()));
		var best = results.stream().min(max ? order.reversed() : order).orElseThrow();
		return String.join(", ", results.stream().filter(r -> order.compare(r, best) == 0).map(this::name).toList());
	}

	private static String show(Object value) {
		return value == null ? "unavailable" : value.toString();
	}

	Path write(Path root, Map<String, Setup> indexing, Map<String, Object> settings) throws IOException {
		if (results.size() != manifest.arms.size()) {
			throw new IllegalStateException("Incomplete comparison");
		}
		String id = UUID.randomUUID().toString();
		Map<String, String> ranking = new LinkedHashMap<>();
		ranking.put("最高 EX", winners(Summary::ex, true));
		ranking.put("最低估算费用", winners(s -> s.usage.cost, false));
		ranking.put("最低平均任务延迟", winners(s -> s.task.meanMs, false));
		ranking.put("最低每次正确 EX 成本", winners(Summary::costPerCorrectEx, false));
		StringBuilder md = new StringBuilder("# Model comparison " + manifest.mode + " / " + manifest.axis + " / " + id + "\n\n");
		md.append("题集 SHA-256 ")
			.append(manifest.datasetHash)
			.append("\n\n配置 SHA-256 ")
			.append(manifest.configHash)
			.append("\n\n")
			.append(manifest.started)
			.append(" · ")
			.append(manifest.currency)
			.append(" · 仅按 Token 估算，索引费用单列。比率范围 0–1，延迟单位 ms。MOCK 只用于验证计算。\n\n")
			.append("|模型|EX|Strict|Approx|Recall@K|Full Hit@K|Chat In|Chat Out|Embedding In|估算费用|平均任务|P95|任务失败率|ΔEX|Δ费用|每正确 EX 成本|\n")
			.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|\n");
		for (Result r : results) {
			var s = r.summary;
			md.append("|")
				.append(name(r))
				.append("|")
				.append(s.ex)
				.append("|")
				.append(s.exStrict)
				.append("|")
				.append(s.exApprox)
				.append("|")
				.append(s.recall)
				.append("|")
				.append(s.fullHit)
				.append("|")
				.append(show(s.usage.input))
				.append("|")
				.append(show(s.usage.output))
				.append("|")
				.append(show(s.usage.embeddingInput))
				.append("|")
				.append(show(s.usage.cost))
				.append("|")
				.append(s.task.meanMs)
				.append("|")
				.append(s.task.p95Ms)
				.append("|")
				.append(s.taskFailureRate)
				.append("|")
				.append(r.deltaEx)
				.append("|")
				.append(show(r.deltaCost))
				.append("|")
				.append(show(s.costPerCorrectEx))
				.append("|\n");
		}
		md.append("\n");
		ranking.forEach((key, value) -> md.append("- ").append(key).append("  ").append(value).append("\n"));
		for (Result r : results) {
			var s = r.summary;
			md.append("\n## ")
				.append(name(r))
				.append("\n\n- 失败阶段 ")
				.append(s.failures)
				.append("\n- 请求失败率 / SQL 失败率 / 答错率 / 用量不完整率  ")
				.append(show(s.requestFailureRate))
				.append(" / ")
				.append(s.sqlFailureRate)
				.append(" / ")
				.append(s.wrongResultRate)
				.append(" / ")
				.append(show(s.missingUsageRate))
				.append("\n- 请求 / 检索 / 任务  ")
				.append(show(s.request))
				.append(" / ")
				.append(s.retrieval)
				.append(" / ")
				.append(s.task)
				.append("\n- 客户端回放 / 未命中  ")
				.append(s.hits)
				.append(" / ")
				.append(s.misses)
				.append("\n");
			if (r.deltaCost != null && r.deltaCost.signum() < 0 && r.deltaEx < 0) {
				md.append("- 相对首组费用下降且 EX 下降，未检验统计显著性。\n");
			}
		}
		md.append("\n## 离线索引\n\n");
		indexing.forEach((key, init) -> md.append("- ")
			.append(key)
			.append("  ")
			.append(show(init.usage.cost))
			.append(" / ")
			.append(init.initMillis)
			.append(" ms\n"));
		md.append(
				"\n## 逐题配对\n\n|ID|模型|EX|Recall@K|Full Hit|阶段|用量缺失或部分|估算费用|耗时 ms|\n|---|---|---|---|---|---|---|---|---|\n");
		for (int i = 0; i < manifest.ids.size(); i++) {
			for (var r : results) {
				var q = r.questions.get(i);
				md.append("|")
					.append(q.id)
					.append("|")
					.append(name(r))
					.append("|")
					.append(q.ex)
					.append("|")
					.append(q.recall)
					.append("|")
					.append(q.fullHit)
					.append("|")
					.append(Objects.toString(q.failureStage, "-"))
					.append("|")
					.append(q.usage.partial + q.usage.unavailable)
					.append("|")
					.append(show(q.usage.cost))
					.append("|")
					.append(q.taskNs / 1e6)
					.append("|\n");
			}
		}
		Files.createDirectories(root);
		Path dir = Files.createDirectory(root.resolve(manifest.mode + "-" + manifest.axis + "-" + id));
		BenchmarkReportWriter.writeFiles(dir,
				Map.of("experimentId", id, "manifest", manifest, "settings", settings, "indexing", indexing, "results",
						results, "ranking", ranking, "pairedIds", manifest.ids, "finished", Instant.now()),
				md.toString());
		return dir;
	}

}
