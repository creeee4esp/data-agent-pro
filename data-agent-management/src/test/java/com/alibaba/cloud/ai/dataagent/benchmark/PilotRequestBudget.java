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
import java.net.URI;
import java.util.HashSet;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.retry.support.RetrySynchronizationManager;

/** 离线测试可用固定预留，真实实验必须先持久化预留，再按供应商 Usage 结算。 */
final class PilotRequestBudget implements ClientHttpRequestInterceptor {

	static final int OUTPUT = 16000;

	static final int INPUT = 1048576;

	static final int TOKENS = INPUT + OUTPUT;

	static final BigDecimal WORST = new BigDecimal("0.30").multiply(BigDecimal.valueOf(INPUT))
		.add(new BigDecimal("1.20").multiply(BigDecimal.valueOf(OUTPUT))).movePointLeft(6);

	private static final URI ENDPOINT = URI.create(BenchmarkConfig.DEEPSEEK_URL + BenchmarkConfig.DEEPSEEK_PATH);

	private static final ObjectMapper JSON = new ObjectMapper();

	private final BigDecimal cap;

	private final int perCell;

	private final int tokenLimit;

	private final int global;

	private final Set<String> seen = new HashSet<>();

	private String cell;

	private int attempts;

	private int used;

	private String stopped;

	private PilotBudgetLedger ledger;

	PilotRequestBudget(PilotBudgetLedger ledger) {
		this(PilotBudgetLedger.LIMIT, 12, 12 * TOKENS, 1200);
		this.ledger = java.util.Objects.requireNonNull(ledger);
		this.attempts = ledger.count();
	}

	boolean persistent() {
		return ledger != null;
	}

	PilotRequestBudget(BigDecimal cap, int perCell, int tokenLimit, int global) {
		if (cap.signum() <= 0 || perCell < 1 || perCell > 12 || tokenLimit < 1 || global < 1 || global > 1200) {
			throw new IllegalArgumentException("Invalid Schema ablation limits");
		}
		this.cap = cap;
		this.perCell = perCell;
		this.tokenLimit = tokenLimit;
		this.global = global;
	}

	synchronized void begin(String question, String group) {
		check();
		cell = question + "/" + group;
		if (!seen.add(cell) || persistent() && ledger.contains(cell)) {
			stop("duplicate cell");
		}
		used = 0;
	}

	synchronized int attempts() {
		return attempts;
	}

	synchronized BigDecimal reserved() {
		return persistent() ? ledger.total() : WORST.multiply(BigDecimal.valueOf(attempts));
	}

	synchronized void check() {
		if (stopped != null) {
			throw new IllegalStateException(stopped);
		}
	}

	private void stop(String reason) {
		stopped = "Schema ablation stopped at " + cell + " (" + reason + "), attempts=" + attempts + ", reservedUSD=" + reserved();
		check();
	}

	private synchronized void reserve(HttpRequest request, byte[] body) {
		check();
		if (cell == null || request.getMethod() != HttpMethod.POST || !ENDPOINT.equals(request.getURI())) {
			stop("unexpected request");
		}
		var retry = RetrySynchronizationManager.getContext();
		if (retry != null && retry.getRetryCount() > 0) {
			stop("retry disabled");
		}
		try {
			var json = JSON.readTree(body);
			var max = json.path("max_tokens");
			if (!BenchmarkConfig.DEEPSEEK_MODEL.equals(json.path("model").asText()) || !max.isIntegralNumber()
					|| !max.canConvertToInt() || max.intValue() != OUTPUT || json.has("max_completion_tokens")
					|| json.has("n") && !json.path("n").toString().equals("1")
					|| json.path("stream").asBoolean(false) || !json.path("temperature").isNumber()
					|| json.path("temperature").doubleValue() != 0 || !"disabled".equals(json.at("/thinking/type").asText())) {
				stop("unpriced model or options");
			}
		}
		catch (IOException invalid) {
			stop("invalid request");
		}
		if (used >= perCell || (used + 1L) * TOKENS > tokenLimit || attempts >= global
				|| reserved().add(WORST).compareTo(cap) > 0) {
			stop("budget exhausted");
		}
		attempts++;
		used++;
	}

	@Override
	public synchronized ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
			throws IOException {
		reserve(request, body);
		if (!persistent()) {
			return execution.execute(request, body);
		}
		ClientHttpResponse response = null;
		try {
			var entry = ledger.reserve(cell);
			response = execution.execute(request, body);
			if (!response.getStatusCode().is2xxSuccessful()) {
				stopped = "Schema ablation HTTP " + response.getStatusCode().value() + " at " + cell;
				return response;
			}
			var result = JSON.readTree(response.getBody());
			ledger.settle(entry, result.required("usage"), response.getStatusCode().value());
			return response;
		}
		catch (IOException | RuntimeException e) {
			stopped = "Schema ablation transport or settlement failed at " + cell + ": " + e.getClass().getSimpleName();
			if (response != null) {
				response.close();
			}
			throw e;
		}
	}

}
