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

import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.alibaba.cloud.ai.dataagent.service.run.RunIndex.Row;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** 以执行实例而非事件行计数。耗时为纳秒，分位数采用最近秩法。 */
public final class RunStatistics {

	public record Result(String dimension, String key, long runs, long completeArchives, double integrityRatio,
			long count, long completed, long failed, long cancelled, long repeatedNodes, long repeatedAfterFailure,
			long modelCalls, long attempts, long requestFailures, long httpRetries, Long input, Long output, Long total,
			Long cached, long missingUsage, long proposals, long executions, long toolSuccess, long toolFailures,
			long rejected, long toolRetries, long deliveries, long delivered, int timed, Double averageNs, Long p50Ns,
			Long p95Ns) {
	}

	private long afterFailure;

	private long runs, complete, count, completed, failed, cancelled, repeated, calls, http, errors, retries, missing;

	private Long input, output, total, cached;

	private long proposals, executions, success, failures, rejected, toolRetries, deliveries, delivered;

	private final List<Long> times = new ArrayList<>();

	private final Set<UUID> seen = new HashSet<>();

	private static Long add(Long sum, Long value) {
		if (value == null)
			return sum;
		return sum == null ? value : Math.addExact(sum, value);
	}

	private void time(Status status, Long ns) {
		count++;
		if (status == Status.COMPLETED)
			completed++;
		if (status == Status.CANCELLED)
			cancelled++;
		if (isFailure(status))
			failed++;
		if (ns != null && ns >= 0)
			times.add(ns);
	}

	private static boolean isFailure(Status s) {
		return s == Status.FAILED || s == Status.INTERRUPTED || s == Status.TIMED_OUT;
	}

	private void run(RunIndex.Summary s, boolean measure) {
		if (seen.add(s.runId())) {
			runs++;
			if ("COMPLETE".equals(s.integrity()))
				complete++;
			if (measure)
				time(s.status(), s.durationNs());
		}
	}

	private void accept(String by, Row row) {
		var detail = row.start().interaction();
		switch (row.kind()) {
			case "node" -> {
				if (row.start().node().attempt() > 1)
					repeated++;
				if ("node".equals(by) || "nodeId".equals(by))
					time(row.status(), row.duration());
			}
			case "model" -> calls++;
			case "attempt" -> {
				if (!row.http())
					return;
				http++;
				if (detail.attemptNo() > 1)
					retries++;
				if (isFailure(row.status()))
					errors++;
				if ("model".equals(by))
					time(row.status(), row.duration());
				var usage = row.usage();
				input = add(input, usage.input());
				output = add(output, usage.output());
				total = add(total, usage.total());
				cached = add(cached, usage.cached());
				if (usage.total() == null)
					missing++;
			}
			case "tool" -> {
				if ("TOOL_CALL_PROPOSED".equals(row.start().type()))
					proposals++;
			}
			case "execution" -> {
				if (row.end() == null)
					return;
				if ("rejected".equals(row.end().interaction().outcome())
						|| "budget_exceeded".equals(row.end().interaction().outcome())) {
					rejected++;
					return;
				}
				executions++;
				if (detail.attemptNo() > 1)
					toolRetries++;
				if (row.status() == Status.COMPLETED)
					success++;
				if (isFailure(row.status()))
					failures++;
				if ("tool".equals(by))
					time(row.status(), row.duration());
			}
			case "delivery" -> {
				deliveries++;
				if (row.status() == Status.COMPLETED)
					delivered++;
			}
			default -> throw new IllegalArgumentException();
		}
	}

	private Long percentile(double q) {
		return times.isEmpty() ? null : times.get((int) Math.ceil(times.size() * q) - 1);
	}

	private Result result(String by, String key) {
		Collections.sort(times);
		return new Result(by, key, runs, complete, (double) complete / runs, count, completed, failed, cancelled,
				repeated, afterFailure, calls, http, errors, retries, input, output, total, cached, missing, proposals,
				executions, success, failures, rejected, toolRetries, deliveries, delivered, times.size(),
				times.isEmpty() ? null : times.stream().mapToDouble(Long::doubleValue).average().orElseThrow(),
				percentile(.5), percentile(.95));
	}

	static List<Result> group(List<RunIndex> runs, String by, Map<String, String> filters) {
		if (!Set.of("run", "node", "nodeId", "model", "tool").contains(by))
			throw new IllegalArgumentException();
		Map<String, RunStatistics> groups = new TreeMap<>();
		for (var run : runs) {
			var s = run.summary();
			String scope = s.mode() + "/" + s.workflow();
			boolean wall = "run".equals(by);
			if (wall)
				groups.computeIfAbsent(scope, k -> new RunStatistics()).run(s, true);
			Map<String, Status> previousNodes = new java.util.HashMap<>();
			for (Row row : run.rows()) {
				boolean afterError = "node".equals(row.kind())
						&& isFailure(previousNodes.put(row.start().node().nodeId(), row.status()));
				if (!wall && !RunQueryService.rowMatches(row, filters))
					continue;
				String key = switch (by) {
					case "node" -> row.node();
					case "nodeId" ->
						row.start().node() == null ? null : row.start().node().nodeExecutionId().toString();
					case "model" ->
						row.model() == null ? null : row.source() + "/" + row.provider() + "/" + row.model();
					case "tool" -> row.tool();
					default -> "";
				};
				if (key == null)
					continue;
				var stats = groups.computeIfAbsent(wall ? scope : scope + "/" + key, k -> new RunStatistics());
				stats.run(s, false);
				if (afterError)
					stats.afterFailure++;
				stats.accept(by, row);
			}
		}
		return groups.entrySet()
			.stream()
			.skip(Integer.parseInt(filters.getOrDefault("offset", "0")))
			.limit(Integer.parseInt(filters.getOrDefault("limit", "50")))
			.map(e -> e.getValue().result(by, e.getKey()))
			.toList();
	}

	static String csv(List<Result> results) {
		var json = new ObjectMapper();
		var out = new StringBuilder("version");
		for (var field : Result.class.getRecordComponents())
			out.append(',').append(field.getName());
		for (Result result : results) {
			out.append("\r\n2");
			var values = json.valueToTree(result);
			for (var field : Result.class.getRecordComponents()) {
				var cell = values.path(field.getName());
				var text = cell.asText("");
				if (cell.isTextual() && text.stripLeading().matches("(?s)[=+@-].*"))
					text = "'" + text;
				out.append(",\"").append(text.replace("\"", "\"\"")).append('"');
			}
		}
		return out.append("\r\n").toString();
	}


	// 合并原始时长样本，不能对工作流分组的 P95 再做平均。
	static Result aggregate(List<RunIndex> indexes, String key) {
		var totals = new RunStatistics();
		for (var index : indexes) {
			totals.run(index.summary(), true);
			for (Row row : index.rows()) {
				totals.accept("run", row);
			}
		}
		return totals.result("run", key);
	}

}
