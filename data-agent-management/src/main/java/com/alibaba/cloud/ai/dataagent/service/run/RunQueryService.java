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

import com.alibaba.cloud.ai.dataagent.service.run.RunIndex.Row;
import com.alibaba.cloud.ai.dataagent.service.run.RunIndex.Summary;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Event;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

@Service
public class RunQueryService {

	public static final class MissingRecordException extends IOException {

	}

	private static final Set<String> FIELDS = Set.of("run", "agent", "session", "mode", "experiment", "group",
			"question", "status", "integrity", "from", "until", "minTokens", "maxTokens", "minMs", "maxMs", "model",
			"provider", "source", "operation", "maxTokensParam", "temperature", "node", "nodeId", "tool", "rowStatus",
			"minRowMs", "maxRowMs", "offset", "limit", "sort", "callId", "toolId", "executionId");

	private final RunJournal journal;

	private final Map<UUID, RunIndex> index = new HashMap<>();

	private boolean ready;

	public RunQueryService(RunJournal journal) {
		this.journal = journal;
	}

	private FileRunStore files() {
		if (journal.store() instanceof FileRunStore files)
			return files;
		throw new IllegalStateException("Archive unavailable");
	}

	public synchronized int rebuild() throws IOException {
		ready = false;
		index.clear();
		for (UUID id : files().runs())
			refresh(id);
		ready = true;
		return index.size();
	}

	private void refresh(UUID id) throws IOException {
		var store = files();
		store.dirty().remove(id);
		try {
			index.put(id, RunIndex.build(store, id, journal.running(id)));
		}
		catch (IOException | RuntimeException e) {
			index.remove(id);
			store.dirty().add(id);
			throw new IOException("Cannot rebuild run projection: " + id, e);
		}
	}

	private synchronized void update() throws IOException {
		if (!ready)
			rebuild();
		else
			for (UUID id : List.copyOf(files().dirty()))
				refresh(id);
	}

	private synchronized RunIndex checked(UUID id) throws IOException {
		// 精确查询无需先逐份验证不相关的历史正文。
		if (!index.containsKey(id) || files().dirty().contains(id)) {
			if (!java.nio.file.Files.isDirectory(files().directory(id)))
				throw new MissingRecordException();
			refresh(id);
		}
		var run = index.get(id);
		if (run == null)
			throw new MissingRecordException();
		return run;
	}

	public Summary summary(UUID id) throws IOException {
		return checked(id).summary();
	}

	public record Tree(Summary run, List<Event> events, Map<UUID, List<UUID>> children, List<Row> rows,
			List<String> issues) {
	}

	public Tree tree(UUID id) throws IOException {
		var data = checked(id);
		var children = new LinkedHashMap<UUID, List<UUID>>();
		for (Event e : data.events()) {
			if (e.parentEventId() != null)
				children.computeIfAbsent(e.parentEventId(), k -> new ArrayList<>()).add(e.eventId());
		}
		return new Tree(data.summary(), data.events(), children, data.rows(), data.issues());
	}

	public List<Event> timeline(UUID id, Map<String, String> f) throws IOException {
		validate(f);
		return page(checked(id).events().stream(), f);
	}

	public byte[] payload(UUID id, UUID ref) throws IOException {
		var payload = checked(id).events()
			.stream()
			.flatMap(RunIndex::references)
			.filter(p -> ref.equals(p.id()))
			.findFirst()
			.orElseThrow(MissingRecordException::new);
		try {
			return files().load(id, payload);
		}
		catch (IOException e) {
			files().dirty().add(id);
			throw e;
		}
	}

	private static void validate(Map<String, String> f) {
		if (!FIELDS.containsAll(f.keySet())
				|| f.values().stream().anyMatch(v -> v == null || v.isBlank() || v.length() > 256)
				|| !Set.of("newest", "oldest", "duration", "tokens").contains(f.getOrDefault("sort", "newest")))
			throw new IllegalArgumentException();
		int offset = Integer.parseInt(f.getOrDefault("offset", "0")),
				limit = Integer.parseInt(f.getOrDefault("limit", "50"));
		if (offset < 0 || offset > 1000000 || limit < 1 || limit > 200)
			throw new IllegalArgumentException();
	}

	private static <T> List<T> page(Stream<T> items, Map<String, String> f) {
		return items.skip(Integer.parseInt(f.getOrDefault("offset", "0")))
			.limit(Integer.parseInt(f.getOrDefault("limit", "50")))
			.toList();
	}

	private static boolean matches(Map<String, String> f, String key, Object value) {
		return !f.containsKey(key) || f.get(key).equals(Objects.toString(value, null));
	}

	private static boolean range(Map<String, String> f, String unit, Long value, long factor) {
		String min = f.get("min" + unit), max = f.get("max" + unit);
		return (min == null || value != null && value >= Math.multiplyExact(Long.parseLong(min), factor))
				&& (max == null || value != null && value <= Math.multiplyExact(Long.parseLong(max), factor));
	}

	private static boolean runMatches(Summary s, Map<String, String> f) {
		return matches(f, "run", s.runId()) && matches(f, "agent", s.agent()) && matches(f, "session", s.session())
				&& matches(f, "mode", s.mode()) && matches(f, "experiment", s.experiment())
				&& matches(f, "group", s.group()) && matches(f, "question", s.question())
				&& matches(f, "status", s.status()) && matches(f, "integrity", s.integrity())
				&& (!f.containsKey("from")
						|| s.started() != null && !s.started().isBefore(Instant.parse(f.get("from"))))
				&& (!f.containsKey("until")
						|| s.started() != null && s.started().isBefore(Instant.parse(f.get("until"))))
				&& range(f, "Tokens", s.missingUsage() > 0 ? null : s.tokens(), 1)
				&& range(f, "Ms", s.durationNs(), 1000000);
	}

	static boolean rowMatches(Row row, Map<String, String> f) {
		var n = row.start().node();
		var link = row.start().interaction();
		return matches(f, "model", row.model()) && matches(f, "provider", row.provider())
				&& matches(f, "operation", row.operation()) && matches(f, "source", row.source())
				&& matches(f, "temperature", row.temperature()) && matches(f, "maxTokensParam", row.maxTokens())
				&& matches(f, "node", row.node()) && matches(f, "nodeId", n == null ? null : n.nodeExecutionId())
				&& matches(f, "tool", row.tool()) && matches(f, "callId", link == null ? null : link.modelCallId())
				&& matches(f, "toolId", link == null ? null : link.toolCallId())
				&& matches(f, "executionId", row.start().executionId()) && matches(f, "rowStatus", row.status())
				&& range(f, "RowMs", row.duration(), 1000000);
	}

	private synchronized List<RunIndex> select(Map<String, String> f) throws IOException {
		validate(f);
		Stream<RunIndex> candidates;
		if (f.containsKey("run")) {
			try {
				candidates = Stream.of(checked(UUID.fromString(f.get("run"))));
			}
			catch (MissingRecordException missing) {
				return List.of();
			}
		}
		else {
			update();
			candidates = index.values().stream();
		}
		boolean filter = f.keySet()
			.stream()
			.anyMatch(Set.of("model", "provider", "operation", "source", "temperature", "maxTokensParam", "node",
					"nodeId", "tool", "callId", "toolId", "executionId", "rowStatus", "minRowMs",
					"maxRowMs")::contains);
		Comparator<RunIndex> order = switch (f.getOrDefault("sort", "newest")) {
			case "duration" ->
				Comparator.comparing(i -> i.summary().durationNs(), Comparator.nullsLast(Comparator.reverseOrder()));
			case "tokens" ->
				Comparator.comparing(i -> i.summary().tokens(), Comparator.nullsLast(Comparator.reverseOrder()));
			case "oldest" ->
				Comparator.comparing(i -> i.summary().started(), Comparator.nullsLast(Comparator.naturalOrder()));
			default ->
				Comparator.comparing(i -> i.summary().started(), Comparator.nullsLast(Comparator.reverseOrder()));
		};
		return candidates.filter(i -> runMatches(i.summary(), f))
			.filter(i -> !filter || i.rows().stream().anyMatch(row -> rowMatches(row, f)))
			.sorted(order.thenComparing(i -> i.summary().runId()))
			.toList();
	}

	public List<Summary> list(Map<String, String> f) throws IOException {
		return page(select(f).stream().map(RunIndex::summary), f);
	}

	public List<Row> rows(String kind, Map<String, String> f) throws IOException {
		if (!Set.of("node", "model", "attempt", "tool", "execution", "delivery", "all").contains(kind))
			throw new IllegalArgumentException();
		return page(select(f).stream()
			.flatMap(i -> i.rows().stream())
			.filter(r -> ("all".equals(kind) || kind.equals(r.kind())) && rowMatches(r, f)), f);
	}

	public List<RunStatistics.Result> statistics(String by, Map<String, String> f) throws IOException {
		return RunStatistics.group(select(f), by, f);
	}

	private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
		.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

	public String export(String format, Map<String, String> f) throws IOException {
		if ("csv".equals(format))
			return statisticsCsv("run", f);
		var out = new StringBuilder();
		if ("events".equals(format)) {
			if (!f.keySet().equals(Set.of("run")))
				throw new IllegalArgumentException();
			var run = checked(UUID.fromString(f.get("run")));
			out.append(JSON.writeValueAsString(Map.of("version", 2, "summary", run.summary(), "issues", run.issues())))
				.append('\n');
			for (Event e : run.events()) {
				out.append(JSON.writeValueAsString(e)).append('\n');
				if (out.length() > 8388608)
					throw new IllegalArgumentException("Export too large");
			}
		}
		else if ("summaries".equals(format)) {
			for (Summary s : list(f))
				out.append(JSON.writeValueAsString(Map.of("version", 2, "summary", s))).append('\n');
		}
		else
			throw new IllegalArgumentException();
		return out.toString();
	}

	public String statisticsCsv(String by, Map<String, String> f) throws IOException {
		return RunStatistics.csv(statistics(by, f));
	}

	public record Entry(Summary run, RunStatistics.Result metrics) {
	}

	public record RunPage(int total, List<Entry> items) {
	}

	public RunPage records(Map<String, String> filters) throws IOException {
		var selected = select(filters);
		var items = page(selected.stream(), filters).stream()
			.map(index -> new Entry(index.summary(), RunStatistics.aggregate(List.of(index), index.summary().runId().toString())))
			.toList();
		return new RunPage(selected.size(), items);
	}

	public record Overview(RunStatistics.Result totals, Map<String, Long> statuses, long bucketDays,
			List<RunStatistics.Result> trend, List<RunStatistics.Result> models, List<RunStatistics.Result> nodes,
			List<RunStatistics.Result> tools) {
	}

	public Overview overview(Map<String, String> filters) throws IOException {
		var selected = select(filters);
		Map<String, Long> statuses = new java.util.TreeMap<>();
		var days = new java.util.LongSummaryStatistics();
		for (var index : selected) {
			Summary s = index.summary();
			statuses.merge(s.status().name(), 1L, Long::sum);
			if (s.started() != null)
				days.accept(Math.floorDiv(s.started().getEpochSecond(), 86400));
		}
		// UTC 日桶，超过 31 天按等宽区间聚合，不补造缺失日期。
		long width = days.getCount() == 0 ? 1 : (days.getMax() - days.getMin()) / 31 + 1;
		Map<Long, List<RunIndex>> buckets = new java.util.TreeMap<>();
		for (var index : selected) {
			var start = index.summary().started();
			if (start != null) {
				long day = Math.floorDiv(start.getEpochSecond(), 86400);
				long bucket = day - (day - days.getMin()) % width;
				buckets.computeIfAbsent(bucket, k -> new ArrayList<>()).add(index);
			}
		}
		var trend = buckets.entrySet().stream()
			.map(e -> RunStatistics.aggregate(e.getValue(), java.time.LocalDate.ofEpochDay(e.getKey()).toString()))
			.toList();
		// 与 run 维度一致，筛选命中后展示整次运行的消耗。
		var limit = Map.of("limit", "200");
		return new Overview(selected.isEmpty() ? null : RunStatistics.aggregate(selected, "all"), statuses, width,
				trend, RunStatistics.group(selected, "model", limit), RunStatistics.group(selected, "node", limit),
				RunStatistics.group(selected, "tool", limit));
	}

}
