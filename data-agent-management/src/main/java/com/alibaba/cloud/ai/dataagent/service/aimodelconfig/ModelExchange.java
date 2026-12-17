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
package com.alibaba.cloud.ai.dataagent.service.aimodelconfig;

import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Interaction;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.ai.model.ModelOptionsUtils;
import org.springframework.ai.openai.api.OpenAiApi.Usage;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 每次 HTTP 交换一份。只旁路复制调用方已经读取的 JSON 字节，不二次读取响应。 */
final class ModelExchange {

	private final InteractionSession session;

	private final InteractionSession.Call call;

	private final UUID id = UUID.randomUUID();

	private final Instant start = Instant.now();

	private final long clock = System.nanoTime();

	private final UUID event;

	private final StreamAssembly stream;

	private final List<JournalTools.Delivery> deliveries;

	private final CaptureBuffer bytes = new CaptureBuffer();

	private static final class CaptureBuffer extends ByteArrayOutputStream {

		private int mark;

		void mark() {
			mark = count;
		}

		void rewind() {
			count = mark;
		}

	}

	private boolean oversized;

	private boolean ended;

	private boolean proposalsRecorded;

	private boolean rejected;

	private int historySize;

	private volatile Integer status;

	private volatile String requestId;

	ModelExchange(InteractionSession session, InteractionSession.Call call, String kind, Object request) {
		this.session = session;
		this.call = call;
		this.stream = "STREAM".equals(kind) ? new StreamAssembly() : null;
		call.attempts++;
		Map<String, Object> input = new LinkedHashMap<>();
		input.put("boundary", stream == null ? "rest_client_json" : "openai_request_dto");
		input.put("retry_reason", call.error == null ? null : call.error.getClass().getName());
		JsonNode body = null;
		try {
			body = request instanceof byte[] data ? ModelOptionsUtils.OBJECT_MAPPER.readTree(data)
					: ModelOptionsUtils.OBJECT_MAPPER.valueToTree(request);
			input.put("request", body);
			if ("EMBEDDING".equals(kind)) {
				var texts = body.path("input");
				input.put("input_count", texts.isArray() && !texts.path(0).isNumber() ? texts.size() : 1);
			}
		}
		catch (IOException | RuntimeException failure) {
			input.put("capture_error", failure.getClass().getName());
		}
		event = session.recorder.write("MODEL_ATTEMPT_STARTED", call.event, detail(null, null), Status.RUNNING, start,
				null, input, null, null);
		historySize = body == null ? 0 : body.path("messages").size();
		deliveries = session.tools.deliver(body, call.id, id, event);
	}

	private Interaction detail(String span, String outcome) {
		return new Interaction(2, call.id, id, call.attempts, null, null, null, status, span, outcome);
	}

	void response(int code, HttpHeaders headers) {
		status = code;
		requestId = headers.getFirst("x-request-id");
	}

	ClientHttpResponse tap(ClientHttpResponse original) {
		return new ClientHttpResponse() {
			private InputStream body;

			@Override
			public HttpStatusCode getStatusCode() throws IOException {
				var code = original.getStatusCode();
				response(code.value(), original.getHeaders());
				return code;
			}

			@Override
			public String getStatusText() throws IOException {
				return original.getStatusText();
			}

			@Override
			public HttpHeaders getHeaders() {
				return original.getHeaders();
			}

			@Override
			public void close() {
				original.close();
			}

			@Override
			public InputStream getBody() throws IOException {
				if (body == null) {
					body = new FilterInputStream(original.getBody()) {
						// RestClient 会预读一个字节检查空响应。同步回退观察游标，避免重复写入首字节。
						@Override
						public synchronized void mark(int readlimit) {
							super.mark(readlimit);
							bytes.mark();
						}

						@Override
						public synchronized void reset() throws IOException {
							super.reset();
							bytes.rewind();
						}

						@Override
						public int read() throws IOException {
							int value = super.read();
							if (value != -1 && room(1))
								bytes.write(value);
							return value;
						}

						@Override
						public int read(byte[] buffer, int offset, int len) throws IOException {
							int count = super.read(buffer, offset, len);
							if (count > 0 && room(count))
								bytes.write(buffer, offset, count);
							return count;
						}
					};
				}
				return body;
			}
		};
	}

	private boolean room(int count) {
		oversized |= bytes.size() + count > 16 * 1024 * 1024;
		return !oversized;
	}

	void chunk(String data) {
		synchronized (session) {
			if (ended)
				return;
			stream.accept(data);
			// 框架可在 [DONE] 到达前调度工具。此时只能确认提议，不能结算 Usage。
			if (!proposalsRecorded && stream.toolFinish()) {
				session.tools.propose(stream.response(new LinkedHashMap<>(), false), call.id, id, event, historySize);
				proposalsRecorded = true;
			}
		}
	}

	void reject(Throwable error) {
		synchronized (session) {
			rejected = true;
			finish(null, null, null, Status.FAILED, error, false);
		}
	}

	void finish(String model, Usage usage, String span, Status state, Throwable failure, boolean done) {
		synchronized (session) {
			if (ended)
				return;
			ended = true;
			long duration = System.nanoTime() - clock;
			Map<String, Object> output = new LinkedHashMap<>();
			output.put("model", model);
			output.put("provider_request_id", requestId);
			output.put("error_type", failure == null ? null : failure.getClass().getName());
			// 异常正文可能包含请求头、代理凭据或任意业务文本。
			if (failure != null)
				output.put("error_message", "omitted_by_policy");
			JsonNode body = null;
			if (stream != null && state == Status.COMPLETED && (!done || !stream.finished()))
				state = Status.INTERRUPTED;
			if (status != null && status >= 400 && state == Status.COMPLETED)
				state = Status.FAILED;
			try {
				if (stream != null) {
					body = stream.response(output, done);
				}
				else if (!oversized && bytes.size() > 0 && state == Status.COMPLETED) {
					body = ModelOptionsUtils.OBJECT_MAPPER.readTree(bytes.toByteArray());
				}
				if (body != null && body.has("data")) {
					var vector = body.at("/data/0/embedding");
					if (vector.isArray())
						output.put("dimensions", vector.size());
				}
			}
			catch (IOException | RuntimeException error) {
				output.put("capture_error", error.getClass().getName());
			}
			output.put("response", body);
			output.put("response_capture", oversized ? "over_limit" : body == null ? "unavailable"
					: stream == null ? "json" : stream.complete(done) ? "assembled" : "partial");
			output.put("usage_status", state == Status.COMPLETED
					? UsageObservedOpenAiApi.usageStatus(usage, body != null && body.has("data")) : "unavailable");
			UUID end = session.recorder.write(rejected ? "MODEL_ATTEMPT_REJECTED" : "MODEL_ATTEMPT_" + state, event,
					detail(span, rejected ? "local_preparation" : null), state, start, duration, null, output, failure);
			session.tools.confirm(deliveries, state, failure);
			if (!proposalsRecorded && body != null && state == Status.COMPLETED
					&& (stream == null || stream.complete(done)))
				session.tools.propose(body, call.id, id, end, historySize);
			session.finished(this, call, state, failure);
		}
	}

}
