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

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** 运行级追加日志。父事件表示因果关系，sequenceNo 表示本次运行内的记录顺序。 */
public interface RunStore {

	enum Status {

		RUNNING, WAITING_FOR_USER, COMPLETED, FAILED, CANCELLED, TIMED_OUT, INTERRUPTED

	}

	enum Capture {

		COMPLETE, PARTIAL, REDACTED, FAILED, NOT_COLLECTED

	}

	record Payload(UUID id, Capture status, long bytes, String sha256, String reason, String policyVersion,
			List<String> omissions) {

		public Payload(UUID id, Capture status, long bytes, String sha256, String reason) {
			this(id, status, bytes, sha256, reason, null, List.of());
		}

		static Payload absent(String reason) {
			return new Payload(null, Capture.NOT_COLLECTED, 0, null, reason);
		}

	}

	record Node(UUID nodeExecutionId, String nodeId, String nodeName, int attempt, String parentNodeId,
			UUID parentNodeExecutionId) {
	}

	record Interaction(int schemaVersion, UUID modelCallId, UUID modelAttemptId, int attemptNo, UUID toolCallId,
			UUID toolExecutionId, UUID receiverCallId, Integer httpStatus, String spanId, String outcome) {
	}

	record Event(UUID runId, UUID executionId, String traceId, UUID eventId, UUID parentEventId, long sequenceNo,
			String type, Status status, String workflow, Instant startTime, Instant endTime, Long durationNs, Node node,
			Payload input, Payload output, Payload mergedState, String error, boolean writeGap,
			Interaction interaction) {
	}

	record History(List<Event> events, List<String> issues) {
	}

	void append(Event event) throws IOException;

	Payload save(UUID runId, Object data) throws IOException;

	History read(UUID runId) throws IOException;

	byte[] load(UUID runId, Payload payload) throws IOException;

	List<UUID> runs() throws IOException;

}
