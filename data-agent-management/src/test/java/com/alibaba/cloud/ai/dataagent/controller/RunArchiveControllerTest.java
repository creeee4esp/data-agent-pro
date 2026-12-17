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

import com.alibaba.cloud.ai.dataagent.config.WebFluxSecurityConfiguration;
import com.alibaba.cloud.ai.dataagent.security.AgentApiKeyReactiveAuthenticationManager;
import com.alibaba.cloud.ai.dataagent.security.AgentApiKeyServerAuthenticationConverter;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import com.alibaba.cloud.ai.dataagent.mapper.AgentMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.security.ApiKeyCredentialService;
import com.alibaba.cloud.ai.dataagent.service.run.RunJournal;
import com.alibaba.cloud.ai.dataagent.service.run.RunQueryService;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.reactive.server.WebTestClient;
import java.nio.file.Path;
import java.util.List;
import java.io.IOException;
import java.util.Map;

import static org.mockito.Mockito.mock;

class RunArchiveControllerTest {

	@TempDir
	Path dir;

	RunJournal journal;

	WebTestClient client;

	String url = "/api/runs/" + RunJournal.runId("a");

	String body;

	@EnableWebFlux
	static class Routes {
	}

	final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();

	@BeforeEach
	void setup() throws IOException {
		var settings = new DataAgentProperties();
		var config = settings.getRunRecording();
		var source = new YamlPropertySourceLoader().load("defaults", new ClassPathResource("application.yml")).get(0);
		context.getEnvironment().getPropertySources().addFirst(source);
		for (String flag : List.of("enabled", "managed", "query-enabled", "interactions-enabled")) {
			org.junit.jupiter.api.Assertions.assertEquals(Boolean.TRUE,
					source.getProperty("spring.ai.alibaba.data-agent.run-recording." + flag));
		}
		config.setEnabled(true);
		config.setManaged(true);
		config.setDirectory(dir.toString());
		journal = new RunJournal(settings);
		context.registerBean(AgentMapper.class, () -> mock(AgentMapper.class));
		context.registerBean(RunQueryService.class, () -> new RunQueryService(journal));
		context.register(Routes.class, WebFluxSecurityConfiguration.class, ApiKeyCredentialService.class,
				AgentApiKeyReactiveAuthenticationManager.class, AgentApiKeyServerAuthenticationConverter.class,
				RunArchiveController.class);
		context.refresh();
		client = WebTestClient.bindToApplicationContext(context).build();
		journal.start("a", false, "graph", null, Map.of("q", "synthetic"), "1", "s")
			.finish(RunStore.Status.COMPLETED, null, "answer");
		journal.start("b", false, "graph", null, "other", "1", "other")
			.finish(RunStore.Status.COMPLETED, null, "answer");
		body = url + "/payload/" + journal.store().read(RunJournal.runId("a")).events().get(1).input().id();
	}

	@AfterEach
	void close() throws IOException {
		context.close();
		journal.close();
	}

	@Test
	void publicArchiveDoesNotDisableBusinessSecurity() {
		client.get().uri("/api/stream/search").exchange().expectStatus().isUnauthorized();
		for (String path : List.of(url, "/api/runs/rows/node", "/api/runs/statistics/run", "/api/runs/export/run"))
			client.get().uri(path).exchange().expectStatus().isOk();
	}

	@Test
	void readsAllSessionsAndPayload() {
		client.get().uri("/api/runs").exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(2);
		client.get().uri("/api/runs/" + RunJournal.runId("b")).exchange().expectStatus().isOk();
		client.get().uri(body).exchange().expectStatus().isOk().expectBody().jsonPath("$.q").isEqualTo("synthetic");
		client.get()
			.uri("/api/runs/export/summaries")
			.exchange()
			.expectStatus()
			.isOk()
			.expectHeader()
			.valueEquals("Cache-Control", "no-store");
		client.get().uri(url + "/payload/" + RunJournal.runId("unknown")).exchange().expectStatus().isNotFound();
		client.get().uri("/api/runs/" + RunJournal.runId("unknown")).exchange().expectStatus().isNotFound();
		client.delete().uri(url).exchange().expectStatus().isEqualTo(405);
	}

	@Test
	void overviewAndPageIncludeBothSessions() {
		client.get().uri("/api/runs/overview").exchange().expectStatus().isOk().expectBody()
			.jsonPath("$.totals.runs").isEqualTo(2).jsonPath("$.statuses.COMPLETED").isEqualTo(2)
			.jsonPath("$.trend[0].completed").isEqualTo(2);
		client.get().uri("/api/runs/page?limit=1&sort=oldest").exchange().expectStatus().isOk().expectBody()
			.jsonPath("$.total").isEqualTo(2).jsonPath("$.items[0].run.session").isEqualTo("s")
			.jsonPath("$.items[0].metrics.attempts").isEqualTo(0);
		client.get().uri("/api/runs/page?offset=2").exchange().expectStatus().isOk().expectBody()
			.jsonPath("$.total").isEqualTo(2).jsonPath("$.items").isEmpty();
		for (String route : List.of("overview", "page")) {
			client.get().uri("/api/runs/" + route + "?limit=201").exchange().expectStatus().isBadRequest();
		}
	}

	@Test
	void eventsExportIsDistinctFromPaginatedTimeline() throws IOException {
		long lines = journal.store().read(RunJournal.runId("a")).events().size() + 1L;
		String id = RunJournal.runId("a").toString();
		client.get().uri("/api/runs/export/events?run=" + id).exchange().expectStatus().isOk()
			.expectBody(String.class).value(text -> org.junit.jupiter.api.Assertions.assertEquals(lines, text.lines().count()));
		client.get().uri(url + "/events?limit=1").exchange().expectStatus().isOk()
			.expectBody().jsonPath("$[0].sequenceNo").isEqualTo(1).jsonPath("$[1]").doesNotExist();
	}

}
