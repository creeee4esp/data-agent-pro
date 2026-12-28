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
package com.alibaba.cloud.ai.dataagent.service.feedback;

import com.alibaba.cloud.ai.dataagent.config.OpenTelemetryConfig;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LangfuseScoreClient}：请求路径、Basic 认证头和请求体，用 JDK 自带的 HttpServer 做本地 mock。
 */
class LangfuseScoreClientTest {

	private HttpServer server;

	private final List<String> scoreBodies = new CopyOnWriteArrayList<>();

	private final List<String> authHeaders = new CopyOnWriteArrayList<>();

	private final AtomicInteger configLookups = new AtomicInteger();

	private volatile int scoreStatus = 200;

	private volatile String configsBody = "{\"data\":[{\"id\":\"cfg-old\",\"name\":\"user_rating\",\"isArchived\":true},"
			+ "{\"id\":\"cfg-1\",\"name\":\"user_rating\",\"isArchived\":false}]}";

	private OpenTelemetryConfig config;

	@BeforeEach
	void setUp() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/api/public/scores", exchange -> {
			authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
			scoreBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
			byte[] response = "{\"id\":\"x\"}".getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(scoreStatus, response.length);
			exchange.getResponseBody().write(response);
			exchange.close();
		});
		server.createContext("/api/public/score-configs", exchange -> {
			configLookups.incrementAndGet();
			byte[] response = configsBody.getBytes(StandardCharsets.UTF_8);
			exchange.sendResponseHeaders(200, response.length);
			exchange.getResponseBody().write(response);
			exchange.close();
		});
		server.start();
		config = new OpenTelemetryConfig();
		config.setEnabled(true);
		config.setHost("http://127.0.0.1:" + server.getAddress().getPort() + "/");
		config.setPublicKey("pk-test");
		config.setSecretKey("sk-test");
	}

	@AfterEach
	void tearDown() {
		server.stop(0);
	}

	@Test
	void send_postsTheScoreWithBasicAuthAndTheConfigId() throws Exception {
		LangfuseScoreClient client = new LangfuseScoreClient(config);

		assertTrue(client.send("user_rating-t1", "trace-1", 4));
		assertTrue(client.send("user_rating-t1", "trace-1", 2));

		String expectedAuth = "Basic "
				+ Base64.getEncoder().encodeToString("pk-test:sk-test".getBytes(StandardCharsets.UTF_8));
		assertEquals(List.of(expectedAuth, expectedAuth), authHeaders);
		JsonNode body = JsonUtil.getObjectMapper().readTree(scoreBodies.get(0));
		assertEquals("user_rating-t1", body.get("id").asText());
		assertEquals("trace-1", body.get("traceId").asText());
		assertEquals("user_rating", body.get("name").asText());
		assertEquals(4, body.get("value").asInt());
		assertEquals("NUMERIC", body.get("dataType").asText());
		// 跳过已归档的同名配置；配置 id 只查一次
		assertEquals("cfg-1", body.get("configId").asText());
		assertEquals(2, JsonUtil.getObjectMapper().readTree(scoreBodies.get(1)).get("value").asInt());
		assertEquals(1, configLookups.get());
	}

	@Test
	void send_withoutAConfig_omitsTheConfigId() throws Exception {
		configsBody = "{\"data\":[]}";

		assertTrue(new LangfuseScoreClient(config).send("user_rating-t1", "trace-1", 5));

		assertFalse(JsonUtil.getObjectMapper().readTree(scoreBodies.get(0)).has("configId"));
	}

	@Test
	void send_rejectedByLangfuse_returnsFalse() {
		scoreStatus = 400;

		assertFalse(new LangfuseScoreClient(config).send("user_rating-t1", "trace-1", 5));
	}

	@Test
	void disabledOrMissingKeys_sendsNothing() {
		config.setEnabled(false);
		LangfuseScoreClient disabled = new LangfuseScoreClient(config);
		assertFalse(disabled.isEnabled());
		assertFalse(disabled.send("user_rating-t1", "trace-1", 5));

		config.setEnabled(true);
		config.setSecretKey("");
		assertFalse(new LangfuseScoreClient(config).isEnabled());
		assertTrue(scoreBodies.isEmpty());
	}

}
