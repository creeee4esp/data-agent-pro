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
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 往 Langfuse 写评分（rating spec 4.3）：{@code POST /api/public/scores}，Basic 认证。同一个 score id
 * 重复写入会覆盖，改分时用固定的 id。
 * <p>
 * score config 按名字查一次 id 并缓存，查不到就不带 configId。日志里不打印 key。
 */
@Slf4j
@Component
public class LangfuseScoreClient {

	static final String SCORE_NAME = "user_rating";

	private static final Duration TIMEOUT = Duration.ofSeconds(5);

	private final OpenTelemetryConfig config;

	private final HttpClient http;

	/** user_rating 的 score config id；null 表示还没查过，空串表示查过但没有 */
	private volatile String configId;

	public LangfuseScoreClient(OpenTelemetryConfig config) {
		this.config = config;
		this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
	}

	/** Langfuse 开着并且配好了地址和 key */
	public boolean isEnabled() {
		return config.isEnabled() && StringUtils.hasText(config.getHost()) && StringUtils.hasText(config.getPublicKey())
				&& StringUtils.hasText(config.getSecretKey());
	}

	/**
	 * 写入或覆盖一条评分。
	 * @return 是否写入成功；失败只记日志，不抛出
	 */
	public boolean send(String scoreId, String traceId, int value) {
		if (!isEnabled()) {
			return false;
		}
		try {
			Map<String, Object> body = new LinkedHashMap<>();
			body.put("id", scoreId);
			body.put("traceId", traceId);
			body.put("name", SCORE_NAME);
			body.put("value", value);
			body.put("dataType", "NUMERIC");
			String scoreConfigId = scoreConfigId();
			if (StringUtils.hasText(scoreConfigId)) {
				body.put("configId", scoreConfigId);
			}
			HttpRequest request = request("/api/public/scores").header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(JsonUtil.getObjectMapper().writeValueAsString(body),
						StandardCharsets.UTF_8))
				.build();
			HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() / 100 == 2) {
				return true;
			}
			log.warn("Langfuse rejected score {}: HTTP {} {}", scoreId, response.statusCode(), response.body());
			return false;
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			log.warn("Interrupted while sending score {} to Langfuse", scoreId);
			return false;
		}
		catch (Exception e) {
			log.warn("Failed to send score {} to Langfuse: {}", scoreId, e.toString());
			return false;
		}
	}

	/** 按名字查 user_rating 的 score config id，只查一次；查询失败下次再试 */
	private String scoreConfigId() {
		String cached = configId;
		if (cached != null) {
			return cached;
		}
		try {
			HttpResponse<String> response = http.send(request("/api/public/score-configs?limit=100").GET().build(),
					HttpResponse.BodyHandlers.ofString());
			if (response.statusCode() / 100 != 2) {
				log.warn("Failed to list Langfuse score configs: HTTP {}", response.statusCode());
				return null;
			}
			String found = "";
			for (JsonNode item : JsonUtil.getObjectMapper().readTree(response.body()).path("data")) {
				if (SCORE_NAME.equals(item.path("name").asText()) && !item.path("isArchived").asBoolean(false)) {
					found = item.path("id").asText("");
					break;
				}
			}
			configId = found;
			return found;
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		}
		catch (Exception e) {
			log.warn("Failed to look up the Langfuse score config: {}", e.toString());
			return null;
		}
	}

	private HttpRequest.Builder request(String path) {
		String host = config.getHost().endsWith("/") ? config.getHost().substring(0, config.getHost().length() - 1)
				: config.getHost();
		String credentials = config.getPublicKey() + ":" + config.getSecretKey();
		return HttpRequest.newBuilder(URI.create(host + path))
			.timeout(TIMEOUT)
			.header("Authorization",
					"Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
	}

}
