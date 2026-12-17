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
package com.alibaba.cloud.ai.dataagent.controller;

import com.alibaba.cloud.ai.dataagent.constant.Constant;
import com.alibaba.cloud.ai.dataagent.service.run.RunQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/api/runs")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = Constant.PROJECT_PROPERTIES_PREFIX + ".run-recording",
		name = { "enabled", "managed", "query-enabled" }, havingValue = "true")
public class RunArchiveController {

	private final RunQueryService query;

	@FunctionalInterface
	private interface Read {

		Object execute() throws IOException;

	}

	private Mono<ResponseEntity<Object>> read(String content, Read action) {
		return Mono.fromCallable(() -> {
			Object result = action.execute();
			return ResponseEntity.ok()
				.header("Cache-Control", "no-store")
				.header("X-Content-Type-Options", "nosniff")
				.contentType(MediaType.parseMediaType(content))
				.body(result);
		})
			.subscribeOn(Schedulers.boundedElastic())
			.onErrorReturn(RunQueryService.MissingRecordException.class, ResponseEntity.status(HttpStatus.NOT_FOUND).build())
			.onErrorReturn(IllegalArgumentException.class, ResponseEntity.badRequest().build())
			.onErrorReturn(java.time.DateTimeException.class, ResponseEntity.badRequest().build())
			.onErrorReturn(ArithmeticException.class, ResponseEntity.badRequest().build())
			.onErrorReturn(IllegalStateException.class, ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build())
			.onErrorReturn(IOException.class, ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build());
	}

	@GetMapping
	public Mono<ResponseEntity<Object>> list(@RequestParam Map<String, String> filters) {
		return read("application/json", () -> query.list(filters));
	}

	@GetMapping("/page")
	public Mono<ResponseEntity<Object>> records(@RequestParam Map<String, String> filters) {
		return read("application/json", () -> query.records(filters));
	}

	@GetMapping("/overview")
	public Mono<ResponseEntity<Object>> overview(@RequestParam Map<String, String> filters) {
		return read("application/json", () -> query.overview(filters));
	}

	@GetMapping("/{id}")
	public Mono<ResponseEntity<Object>> details(@PathVariable UUID id) {
		return read("application/json", () -> query.tree(id));
	}

	@GetMapping("/{id:[0-9a-fA-F-]+}/events")
	public Mono<ResponseEntity<Object>> events(@PathVariable UUID id,
			@RequestParam Map<String, String> filters) {
		return read("application/json", () -> query.timeline(id, filters));
	}

	@GetMapping("/{id}/payload/{ref}")
	public Mono<ResponseEntity<Object>> payload(@PathVariable UUID id,
			@PathVariable UUID ref) {
		return read("application/json", () -> query.payload(id, ref));
	}

	@GetMapping("/rows/{kind}")
	public Mono<ResponseEntity<Object>> rows(@PathVariable String kind,
			@RequestParam Map<String, String> filters) {
		return read("application/json", () -> query.rows(kind, filters));
	}

	@GetMapping("/statistics/{by}")
	public Mono<ResponseEntity<Object>> statistics(@PathVariable String by,
			@RequestParam Map<String, String> filters) {
		return read("application/json", () -> query.statistics(by, filters));
	}

	@GetMapping("/export/{format}")
	public Mono<ResponseEntity<Object>> export(@PathVariable String format,
			@RequestParam Map<String, String> filters) {
		if (Set.of("events", "summaries").contains(format))
			return read("application/x-ndjson;charset=UTF-8", () -> query.export(format, filters));
		return read("text/csv;charset=UTF-8", () -> query.statisticsCsv(format, filters));
	}

}
