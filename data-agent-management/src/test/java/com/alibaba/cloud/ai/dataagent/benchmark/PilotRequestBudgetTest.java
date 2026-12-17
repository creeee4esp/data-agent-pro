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
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class PilotRequestBudgetTest {

	private static final String URL = "https://api.deepseek.com/chat/completions";

	private static final String BODY = """
			{"model":"deepseek-flash","temperature":0,"max_tokens":16000,"thinking":{"type":"disabled"}}
			""";

	private final AtomicInteger sent = new AtomicInteger();

	@Test
	void recoversReservationsAndSettlements(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws IOException {
		var file = dir.resolve("ledger.json");
		assertThrows(java.nio.file.NoSuchFileException.class, () -> new PilotBudgetLedger(file));
		java.nio.file.Files.writeString(file, """
				{"scope":"P5-m0","stopUSD":"4.50","requests":[]}
				""");
		try (var ledger = new PilotBudgetLedger(file)) {
			assertThrows(java.nio.channels.OverlappingFileLockException.class, () -> new PilotBudgetLedger(file));
			var budget = new PilotRequestBudget(ledger);
			budget.begin("q", "A");
			assertThrows(IOException.class, () -> failNetwork(budget, BODY));
			assertThrows(IllegalStateException.class, budget::check);
		}
		try (var ledger = new PilotBudgetLedger(file)) {
			assertEquals(1, ledger.count());
			assertEquals(0, PilotRequestBudget.WORST.compareTo(ledger.total()));
			assertThrows(IllegalStateException.class, () -> new PilotRequestBudget(ledger).begin("q", "A"));
			var entry = ledger.reserve("q/B");
			var json = new com.fasterxml.jackson.databind.ObjectMapper();
			assertThrows(IllegalArgumentException.class, () -> ledger.settle(entry, json.readTree("{}"), 200));
			ledger.settle(entry, json.readTree("""
					{"prompt_cache_hit_tokens":100,"prompt_cache_miss_tokens":50,"prompt_tokens":150,
					 "completion_tokens":10,"total_tokens":160}
					"""), 200);
		}
		try (var ledger = new PilotBudgetLedger(file)) {
			assertEquals(0, new BigDecimal("0.3338004").compareTo(ledger.total()));
			for (int i = 0; i < 12; i++) {
				ledger.reserve("q/" + i);
			}
			assertThrows(IllegalStateException.class, () -> ledger.reserve("over"));
			assertEquals(14, ledger.count());
		}
	}

	@Test
	void persistentClientBuffersUsageAndReturnsOriginalBody(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
			throws IOException {
		var file = dir.resolve("ledger.json");
		java.nio.file.Files.writeString(file, """
				{"scope":"P5-m0","stopUSD":"4.50","requests":[]}
				""");
		try (var ledger = new PilotBudgetLedger(file)) {
			var budget = new PilotRequestBudget(ledger);
			var response = """
					{"usage":{"prompt_cache_hit_tokens":0,"prompt_cache_miss_tokens":1,"prompt_tokens":1,
					 "completion_tokens":1,"total_tokens":2}}
					""";
			var builder = RestClient.builder().requestInterceptor(budget);
			var server = MockRestServiceServer.bindTo(builder).bufferContent().build();
			server.expect(requestTo(URL)).andRespond(request -> {
				var disk = new com.fasterxml.jackson.databind.ObjectMapper().readTree(file.toFile());
				assertEquals("reserved", disk.at("/requests/0/state").asText());
				return withSuccess(response, MediaType.APPLICATION_JSON).createResponse(request);
			});
			budget.begin("q", "B");
			assertEquals(response, builder.build().post().uri(URL).body(BODY).retrieve().body(String.class));
			assertEquals(0, new BigDecimal("0.0000015").compareTo(ledger.total()));
			server.verify();
		}
	}

	@Test
	void noAdminFallbackAndNoOverwrite(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws IOException {
		assertThrows(IllegalStateException.class, () -> SchemaAblationPilot.database(Map.of()));
		var config = SchemaAblationPilot.database(Map.of("BENCHMARK_DB_PASSWORD", "fixture"));
		assertEquals("benchmark_ro_p5m0", config.getDbUser());
		assertEquals("jdbc:mysql://127.0.0.1:3306/enterprise_dw_p5m0", config.displayJdbcUrl());
		var journal = java.nio.file.Files.createFile(dir.resolve("p5-progress.jsonl"));
		var b = new PilotRequestBudget(BigDecimal.ONE, 1, PilotRequestBudget.TOKENS, 2);
		var group = SchemaAblationPilot.groups().get(0);
		b.begin("q", group.id());
		SchemaAblationPilot.checkpoint(journal, "q", group, b, "started", java.util.List.of());
		assertThrows(IOException.class, () -> failNetwork(b, BODY));
		SchemaAblationPilot.checkpoint(journal, "q", group, b, "attempts", 1);
		var lines = java.nio.file.Files.readAllLines(journal);
		assertEquals(2, lines.size());
		assertEquals(1, new com.fasterxml.jackson.databind.ObjectMapper().readTree(lines.get(1)).get("attempts").asInt());
		assertThrows(IllegalStateException.class, () -> b.begin("q", group.id()));
	}

	private void failNetwork(PilotRequestBudget budget, String body) throws IOException {
		var request = new MockClientHttpRequest(HttpMethod.POST, URL);
		budget.intercept(request, body.getBytes(StandardCharsets.UTF_8), (req, bytes) -> {
			sent.incrementAndGet();
			throw new IOException("simulated");
		});
	}

	@Test
	void attemptsAreReservedBeforeIoAndFailuresDoNotRefund() {
		assertEquals(0, new BigDecimal("0.3337728").compareTo(PilotRequestBudget.WORST));
		for (var b : java.util.List.of(new PilotRequestBudget(BigDecimal.ONE, 1, Integer.MAX_VALUE, 2),
				new PilotRequestBudget(BigDecimal.ONE, 2, PilotRequestBudget.TOKENS, 2),
				new PilotRequestBudget(PilotRequestBudget.WORST, 2, Integer.MAX_VALUE, 2),
				new PilotRequestBudget(BigDecimal.ONE, 2, Integer.MAX_VALUE, 1))) {
			b.begin("q", "B");
			assertThrows(IOException.class, () -> failNetwork(b, BODY));
			assertThrows(IllegalStateException.class, () -> failNetwork(b, BODY));
			assertThrows(IllegalStateException.class, () -> b.begin("q", "C"));
			assertEquals(1, b.attempts());
			assertEquals(PilotRequestBudget.WORST, b.reserved());
		}
		assertEquals(4, sent.get());
	}

	@Test
	void unpricedOrUnboundedRequestNeverReachesTransport() {
		for (String body : java.util.List.of("{}", "invalid", BODY.replace("16000", "16001"),
				BODY.replace("flash", "unknown"), BODY.replace("disabled", "enabled"))) {
			var b = new PilotRequestBudget(BigDecimal.ONE, 2, Integer.MAX_VALUE, 2);
			b.begin("q", "A");
			assertThrows(IllegalStateException.class, () -> failNetwork(b, body));
		}
		assertEquals(0, sent.get());
	}

	@Test
	void providerErrorConsumesReservationWithoutAutomaticRetry() {
		var budget = new PilotRequestBudget(BigDecimal.ONE, 2, 2 * PilotRequestBudget.TOKENS, 2);
		var config = BenchmarkConfig.from(Map.of("benchmark.chat.provider", "deepseek"),
				Map.of("DEEPSEEK_API_KEY", "fixture"));
		var meter = new BenchmarkUsageMeter();
		try {
			var rest = RestClient.builder();
			var server = MockRestServiceServer.bindTo(rest).build();
			server.expect(requestTo(URL)).andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
				.withStatus(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE));
			var model = BenchmarkEnvironment.guardedChat(config, meter, budget, rest);
			budget.begin("q", "B");
			assertThrows(org.springframework.ai.retry.TransientAiException.class,
					() -> ChatClient.create(model).prompt().user("synthetic").call().content());
			server.verify();
			budget.check();
			assertEquals(1, budget.attempts());
			assertEquals("error", meter.drain().attempts().get(0).status());
		}
		finally {
			meter.shutdownMeter();
		}
	}

	@Test
	void actualSpringClientCanOnlySendOneReservedRequestAcrossGroups() {
		var b = new PilotRequestBudget(PilotRequestBudget.WORST, 2, Integer.MAX_VALUE, 2);
		var config = BenchmarkConfig.from(Map.of("benchmark.chat.provider", "deepseek"),
				Map.of("DEEPSEEK_API_KEY", "fixture"));
		var meter = new BenchmarkUsageMeter();
		try {
			var rest = RestClient.builder();
			var server = MockRestServiceServer.bindTo(rest).build();
			server.expect(requestTo(URL)).andRespond(withSuccess("""
					{"id":"fixture","model":"deepseek-flash","choices":[{"index":0,"finish_reason":"stop",
					"message":{"role":"assistant","content":"OK"}}]}
					""", MediaType.APPLICATION_JSON));
			var model = BenchmarkEnvironment.guardedChat(config, meter, b, rest);
			var client = ChatClient.create(model);
			b.begin("q", "A");
			assertEquals("OK", client.prompt().user("synthetic").call().content());
			b.begin("q", "B");
			assertThrows(IllegalStateException.class, () -> client.prompt().user("synthetic").call().content());
			server.verify();
			assertEquals(1, b.attempts());
			var batch = meter.drain();
			assertEquals(1, batch.attempts().size());
			assertEquals("unavailable", batch.attempts().get(0).usage());
		}
		finally {
			meter.shutdownMeter();
		}
	}

}
