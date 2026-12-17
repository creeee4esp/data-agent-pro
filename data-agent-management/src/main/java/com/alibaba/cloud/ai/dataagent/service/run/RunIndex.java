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

import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Event;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Payload;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** 可丢弃投影。只保留事件头和筛选字段，正文由已校验的引用按需读取。 */
public record RunIndex(Summary summary, List<Event> events, List<Row> rows, List<String> issues) {

	private static final ObjectMapper JSON = new ObjectMapper();

	public record Summary(UUID runId, String agent, String session, String mode, String experiment, String group,
			String question, String workflow, Boolean interactionCapture, Instant started, Status status,
			Long durationNs, String collection, String persistence, String integrity, Set<String> models,
			Set<String> providers, Long tokens, long missingUsage, int events, long bytes, int orphanPayloads) {
	}

	public record Usage(Long input, Long output, Long total, Long cached, String status) {
	}

	public record Row(String kind, Event start, Event end, String model, String provider, String source,
			String operation, String temperature, String maxTokens, String promptHash, String tool, Usage usage) {
		public Status status() {
			return end == null ? start.status() : end.status();
		}

		public Long duration() {
			return end == null ? null : end.durationNs();
		}

		public String node() {
			return start.node() == null ? null : start.node().nodeName();
		}

		public boolean http() {
			return "attempt".equals(kind) && end != null && !"MODEL_ATTEMPT_REJECTED".equals(end.type());
		}
	}

	private record Metadata(String provider, String source, String operation, String model, String temperature,
			String maxTokens, String promptHash) {
	}

	private static JsonNode load(FileRunStore files, UUID id, Payload ref, List<String> issues) {
		if (ref != null && ref.id() != null) {
			try {
				return JSON.readTree(files.load(id, ref));
			}
			catch (IOException error) {
				issues.add("INVALID_PAYLOAD:" + ref.id());
			}
		}
		return MissingNode.getInstance();
	}

	static Stream<Payload> references(Event event) {
		return Stream.of(event.input(), event.output(), event.mergedState()).filter(Objects::nonNull);
	}

	private static Long count(JsonNode value) {
		return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0 ? value.longValue()
				: null;
	}

	private static Usage usage(JsonNode data) {
		String state = data.path("usage_status").asText("unavailable");
		if (!"provider_reported".equals(state) && !"partial".equals(state))
			return new Usage(null, null, null, null, "unavailable");
		var u = data.at("/response/usage");
		Long cached = count(u.path("prompt_cache_hit_tokens"));
		if (cached == null)
			cached = count(u.at("/prompt_tokens_details/cached_tokens"));
		Long total = count(u.path("total_tokens"));
		return new Usage(count(u.path("prompt_tokens")), count(u.path("completion_tokens")), total, cached,
				u.isObject() ? state : "unavailable");
	}

	private static String kind(String type) {
		return switch (type) {
			case "NODE_STARTED" -> "node";
			case "MODEL_CALL_STARTED" -> "model";
			case "MODEL_ATTEMPT_STARTED" -> "attempt";
			case "TOOL_CALL_PROPOSED", "TOOL_EXTERNAL_REQUEST" -> "tool";
			case "TOOL_EXECUTION_STARTED" -> "execution";
			case "TOOL_RESULT_DELIVERY_STARTED" -> "delivery";
			default -> null;
		};
	}

	static RunIndex build(FileRunStore files, UUID id, boolean active) throws IOException {
		var history = files.read(id);
		var events = history.events();
		var issues = new ArrayList<>(history.issues());
		if (active)
			issues.remove("UNFINISHED");
		Map<UUID, Event> ends = new HashMap<>();
		Map<UUID, Metadata> calls = new HashMap<>();
		Map<UUID, String> tools = new HashMap<>();
		Set<UUID> attempts = new HashSet<>();
		Set<String> models = new java.util.TreeSet<>(), providers = new java.util.TreeSet<>(), refs = new HashSet<>();
		Set<UUID> segments = new HashSet<>(), profiles = new HashSet<>();
		JsonNode profile = null;
		boolean owned = true, redacted = false, partial = false;
		int orphan = 0;
		long bytes = 0;
		for (Event e : events) {
			segments.add(e.executionId());
			if (e.endTime() != null
					&& e.type().matches("(NODE|MODEL_CALL|MODEL_ATTEMPT|TOOL_EXECUTION|TOOL_RESULT_DELIVERY)_.*")) {
				if (ends.put(e.parentEventId(), e) != null)
					issues.add("DUPLICATE_END");
			}
			if (e.status() == Status.COMPLETED && "NODE_ENDED".equals(e.type())
					&& (e.output() == null || e.output().id() == null)) {
				partial = true;
				issues.add("PARTIAL:NO_NODE_RESULT");
			}
			for (Payload ref : references(e).toList()) {
				if (ref.id() != null)
					refs.add(ref.id() + ".json");
				redacted |= ref.status() == RunStore.Capture.REDACTED;
				partial |= ref.status() == RunStore.Capture.PARTIAL || ref.status() == RunStore.Capture.FAILED;
			}
			if ("EXECUTION_STARTED".equals(e.type())) {
				JsonNode next = load(files, id, e.input(), issues);
				if (!profiles.add(e.executionId()) || next.path("version").asInt() != 2
						|| profile != null && (!next.path("agent").equals(profile.path("agent"))
								|| !next.path("session").equals(profile.path("session"))))
					owned = false;
				if (profile == null)
					profile = next;
			}
			if (e.interaction() == null)
				continue;
			var link = e.interaction();
			switch (e.type()) {
				case "MODEL_CALL_STARTED" -> {
					var p = load(files, id, e.input(), issues);
					calls.put(link.modelCallId(),
							new Metadata(p.path("provider").asText(null), p.path("source").asText(null),
									p.path("call_type").asText(null),
									p.at("/factory_defaults/model").asText(p.path("factory_model").asText(null)), null,
									null, null));
				}
				case "MODEL_ATTEMPT_STARTED" -> {
					var p = load(files, id, e.input(), issues).path("request");
					var m = calls.get(link.modelCallId());
					if (m == null) {
						issues.add("MISSING_CALL");
						continue;
					}
					String hash = p.has("messages")
							? java.util.HexFormat.of()
								.formatHex(FileRunStore.digest().digest(JSON.writeValueAsBytes(p.get("messages"))))
							: null;
					var actual = new Metadata(m.provider, m.source, m.operation, p.path("model").asText(m.model),
							p.path("temperature").asText(null), p.path("max_tokens").asText(null), hash);
					calls.put(link.modelCallId(), actual);
					calls.put(link.modelAttemptId(), actual);
					if (p.isMissingNode())
						partial = true;
				}
				case "TOOL_CALL_PROPOSED", "TOOL_EXTERNAL_REQUEST" ->
					tools.put(link.toolCallId(), load(files, id, e.input(), issues).path("tool_name").asText(null));
				case "TOOL_BINDING_UNRESOLVED" -> issues.add("TOOL_BINDING_UNRESOLVED");
				default -> {
				}
			}
		}
		if (profile == null)
			profile = MissingNode.getInstance();
		if (!events.isEmpty() && !"RUN_CREATED".equals(events.get(0).type()))
			issues.add("MISSING_CREATION");
		if (Files.exists(files.directory(id).resolve(".v2"))
				&& (!profiles.equals(segments) || profile.path("version").asInt() != 2))
			issues.add("MISSING_PROFILE");
		owned &= profiles.equals(segments) && issues.stream()
			.noneMatch(
					i -> i.startsWith("INVALID_EVENT") || i.startsWith("EVENT_GAP") || i.startsWith("MISSING_DIGEST"));
		long missing = 0;
		Long total = null;
		List<Row> rows = new ArrayList<>();
		for (Event e : events) {
			String kind = kind(e.type());
			if (kind == null)
				continue;
			var link = e.interaction();
			Metadata m = link == null ? null
					: calls.get("attempt".equals(kind) ? link.modelAttemptId() : link.modelCallId());
			String tool = link == null ? null : tools.get(link.toolCallId());
			var end = ends.get(e.eventId());
			if (end != null && link != null
					&& (end.interaction() == null
							|| !Objects.equals(link.modelCallId(), end.interaction().modelCallId())
							|| !Objects.equals(link.modelAttemptId(), end.interaction().modelAttemptId())
							|| !Objects.equals(link.toolExecutionId(), end.interaction().toolExecutionId())
							|| !Objects.equals(link.toolCallId(), end.interaction().toolCallId()))) {
				issues.add("MISMATCHED_INTERACTION");
				end = null;
			}
			if (end != null && (!end.executionId().equals(e.executionId()) || !Objects.equals(e.node(), end.node()))) {
				issues.add("MISMATCHED_END");
				end = null;
			}
			Usage usage = null;
			if ("attempt".equals(kind) && end != null && !"MODEL_ATTEMPT_REJECTED".equals(end.type())) {
				if (link == null || link.modelAttemptId() == null || !attempts.add(link.modelAttemptId())) {
					issues.add("INVALID_ATTEMPT");
					continue;
				}
				var response = load(files, id, end.output(), issues);
				usage = usage(response);
				if (end.status() == Status.COMPLETED
						&& !Set.of("json", "assembled").contains(response.path("response_capture").asText("")))
					partial = true;
				if (usage.total() == null)
					missing++;
				else
					total = total == null ? usage.total() : Math.addExact(total, usage.total());
				String actual = response.at("/response/model").asText(null);
				if (actual != null && m != null)
					m = new Metadata(m.provider, m.source, m.operation, actual, m.temperature, m.maxTokens,
							m.promptHash);
				if (m != null && m.model != null)
					models.add(m.model);
				if (m != null && m.provider != null)
					providers.add(m.provider);
			}
			if (m == null)
				m = new Metadata(null, null, null, null, null, null, null);
			rows.add(new Row(kind, e, end, m.model, m.provider, m.source, m.operation, m.temperature, m.maxTokens,
					m.promptHash, tool, usage));
		}
		try (var paths = Files.list(files.directory(id))) {
			for (var path : paths.toList()) {
				String name = path.getFileName().toString();
				if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
					issues.add("UNSAFE_ENTRY");
					continue;
				}
				bytes += Files.size(path);
				if (name.endsWith(".json") && !refs.contains(name))
					orphan++;
				if (name.endsWith(".part") || name.endsWith(".sha256")
						&& Files.notExists(path.resolveSibling(name.substring(0, name.length() - 7))))
					issues.add("UNPUBLISHED");
			}
		}
		if (orphan > 0)
			issues.add("ORPHAN_PAYLOAD");
		Event first = events.isEmpty() ? null : events.get(0),
				last = events.isEmpty() ? null : events.get(events.size() - 1);
		Instant start = first == null ? null : first.startTime();
		boolean ended = last != null && "EXECUTION_ENDED".equals(last.type());
		Long wall = start == null || !ended || last.endTime() == null ? null
				: Duration.between(start, last.endTime()).toNanos();
		boolean broken = issues.stream()
			.anyMatch(i -> !i.startsWith("PARTIAL:") && !i.startsWith("FAILED:") && !i.equals("UNFINISHED"));
		String integrity = active ? "OPEN" : broken || partial || !ended ? "INCOMPLETE" : "COMPLETE";
		var summary = new Summary(id, owned ? profile.path("agent").asText(null) : null,
				owned ? profile.path("session").asText(null) : null, profile.path("mode").asText("unknown"),
				profile.path("experiment").asText(null), profile.path("group").asText(null),
				profile.path("question").asText(null), first == null ? null : first.workflow(),
				profile.has("interactions") ? profile.path("interactions").asBoolean() : null, start,
				ended ? last.status() : Status.RUNNING, wall, partial ? "PARTIAL" : redacted ? "REDACTED" : "CAPTURED",
				issues.contains("WRITE_FAILURE") ? "FAILED" : broken ? "DAMAGED" : "SAVED", integrity,
				Set.copyOf(models), Set.copyOf(providers), total, missing, events.size(), bytes, orphan);
		return new RunIndex(summary, events, List.copyOf(rows), List.copyOf(issues));
	}
}
