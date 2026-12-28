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

import com.alibaba.cloud.ai.dataagent.dto.GraphRequest;
import com.alibaba.cloud.ai.dataagent.enums.GraphEventType;
import com.alibaba.cloud.ai.dataagent.enums.TextType;
import com.alibaba.cloud.ai.dataagent.service.graph.GraphService;
import com.alibaba.cloud.ai.dataagent.service.graph.PauseResult;
import com.alibaba.cloud.ai.dataagent.service.graph.PausedRun;
import com.alibaba.cloud.ai.dataagent.vo.GraphNodeResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GraphControllerTest {

	@Mock
	private GraphService graphService;

	@Mock
	private ServerHttpResponse serverHttpResponse;

	@Mock
	private HttpHeaders httpHeaders;

	private GraphController graphController;

	@BeforeEach
	void setUp() {
		graphController = new GraphController(graphService);
	}

	private void stubResponseHeaders() {
		when(serverHttpResponse.getHeaders()).thenReturn(httpHeaders);
	}

	@Test
	void streamSearch_resumeRequest_passesResumeAndSteerText() {
		stubResponseHeaders();

		graphController.streamSearch("agent-1", "conversation-1", "thread-1", "q", false, null, false, false, true,
				"扣掉退款", false, serverHttpResponse);

		ArgumentCaptor<GraphRequest> requestCaptor = ArgumentCaptor.forClass(GraphRequest.class);
		verify(graphService).graphStreamProcess(any(Sinks.Many.class), requestCaptor.capture());
		assertTrue(requestCaptor.getValue().isResume());
		assertEquals("扣掉退款", requestCaptor.getValue().getSteerText());
	}

	@Test
	void pauseStream_mapsResultToHttpStatus() {
		PausedRun run = PausedRun.builder()
			.threadId("t1")
			.interruptedNode("SQL_GENERATE_NODE")
			.interruptedStepId("SqlGenerateNode-3")
			.interruptedAttempt(1)
			.build();
		when(graphService.pauseStreamProcessing("t1")).thenReturn(PauseResult.paused(run));
		when(graphService.pauseStreamProcessing("t2")).thenReturn(PauseResult.of(PauseResult.Status.NOT_RUNNING));
		when(graphService.pauseStreamProcessing("t3"))
			.thenReturn(PauseResult.of(PauseResult.Status.AWAITING_HUMAN_FEEDBACK));
		when(graphService.pauseStreamProcessing("t4")).thenReturn(PauseResult.of(PauseResult.Status.NOT_PAUSABLE));

		ResponseEntity<Map<String, Object>> paused = graphController.pauseStream("t1");
		assertEquals(HttpStatus.OK, paused.getStatusCode());
		assertEquals("SQL_GENERATE_NODE", paused.getBody().get("node"));
		assertEquals("SqlGenerateNode-3", paused.getBody().get("stepId"));
		assertEquals(HttpStatus.NOT_FOUND, graphController.pauseStream("t2").getStatusCode());
		assertEquals(HttpStatus.CONFLICT, graphController.pauseStream("t3").getStatusCode());
		assertEquals(HttpStatus.CONFLICT, graphController.pauseStream("t4").getStatusCode());
	}

	@Test
	void streamSearch_validRequest_invokesGraphServiceAndReturnsFlux() {
		stubResponseHeaders();
		doAnswer(invocation -> {
			Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = invocation.getArgument(0);
			sink.tryEmitComplete();
			return null;
		}).when(graphService).graphStreamProcess(any(Sinks.Many.class), any(GraphRequest.class));

		StepVerifier
			.create(graphController.streamSearch("agent-1", "conversation-1", "thread-1", "show me sales data", false,
					null, false, false, false, null, false, serverHttpResponse))
			.verifyComplete();

		ArgumentCaptor<GraphRequest> requestCaptor = ArgumentCaptor.forClass(GraphRequest.class);
		verify(graphService).graphStreamProcess(any(Sinks.Many.class), requestCaptor.capture());

		GraphRequest captured = requestCaptor.getValue();
		assertEquals("agent-1", captured.getAgentId());
		assertEquals("conversation-1", captured.getConversationId());
		assertEquals("thread-1", captured.getThreadId());
		assertEquals("show me sales data", captured.getQuery());
		assertFalse(captured.isHumanFeedback());
		verify(httpHeaders).add("Cache-Control", "no-cache");
		verify(httpHeaders).add("Connection", "keep-alive");
		verify(httpHeaders).add("Access-Control-Allow-Origin", "*");
	}

	@Test
	void streamSearch_humanFeedback_passesHumanFeedbackParams() {
		stubResponseHeaders();

		graphController.streamSearch("agent-1", "conversation-2", "thread-2", "approve this plan", true, "looks good",
				false, false, false, null, false, serverHttpResponse);

		ArgumentCaptor<GraphRequest> requestCaptor = ArgumentCaptor.forClass(GraphRequest.class);
		verify(graphService).graphStreamProcess(any(Sinks.Many.class), requestCaptor.capture());

		GraphRequest captured = requestCaptor.getValue();
		assertTrue(captured.isHumanFeedback());
		assertEquals("looks good", captured.getHumanFeedbackContent());
		assertFalse(captured.isRejectedPlan());
	}

	@Test
	void streamSearch_nl2sqlOnly_setsNl2sqlOnlyFlag() {
		stubResponseHeaders();

		graphController.streamSearch("agent-1", "conversation-3", null, "SELECT query", false, null, false, true, false,
				null, false, serverHttpResponse);

		ArgumentCaptor<GraphRequest> requestCaptor = ArgumentCaptor.forClass(GraphRequest.class);
		verify(graphService).graphStreamProcess(any(Sinks.Many.class), requestCaptor.capture());

		GraphRequest captured = requestCaptor.getValue();
		assertTrue(captured.isNl2sqlOnly());
		assertNull(captured.getThreadId());
	}

	@Test
	void streamSearch_protocolEventWithoutText_isNotFilteredOut() {
		stubResponseHeaders();
		doAnswer(invocation -> {
			Sinks.Many<ServerSentEvent<GraphNodeResponse>> sink = invocation.getArgument(0);
			sink.tryEmitNext(ServerSentEvent
				.builder(GraphNodeResponse.builder()
					.agentId("agent-1")
					.threadId("run-1")
					.eventType(GraphEventType.HUMAN_FEEDBACK_REQUIRED)
					.textType(TextType.TEXT)
					.build())
				.build());
			sink.tryEmitComplete();
			return null;
		}).when(graphService).graphStreamProcess(any(Sinks.Many.class), any(GraphRequest.class));

		GraphNodeResponse response = graphController
			.streamSearch("agent-1", "conversation-1", null, "review the plan", true, null, false, false, false, null,
					false, serverHttpResponse)
			.map(ServerSentEvent::data)
			.blockFirst(Duration.ofSeconds(1));

		assertNotNull(response);
		assertEquals(GraphEventType.HUMAN_FEEDBACK_REQUIRED, response.getEventType());
		assertNull(response.getText());
	}

	/** 客户端断开时只停这条连接对应的任务：把本次请求的 sink 交给 GraphService 比对。 */
	@Test
	void streamSearch_clientCancel_reportsDisconnectWithItsOwnSink() {
		stubResponseHeaders();
		ArgumentCaptor<Sinks.Many> sinkCaptor = ArgumentCaptor.forClass(Sinks.Many.class);
		doNothing().when(graphService).graphStreamProcess(sinkCaptor.capture(), any(GraphRequest.class));

		StepVerifier
			.create(graphController.streamSearch("agent-1", "conversation-1", "thread-9", "q", false, null, false,
					false, false, null, false, serverHttpResponse))
			.thenCancel()
			.verify(Duration.ofSeconds(2));

		verify(graphService).clientDisconnected("thread-9", sinkCaptor.getValue());
		verify(graphService, never()).stopStreamProcessing(anyString());
	}

	@Test
	void stopStream_withRunId_stopsExactGraphRun() {
		graphController.stopStream("conversation-4", "run-4");

		verify(graphService).stopStreamProcessing("run-4");
		verify(graphService, never()).stopStreamProcessingByConversationId(anyString());
	}

	@Test
	void stopStream_withoutRunId_stopsConversationRun() {
		graphController.stopStream("conversation-5", null);

		verify(graphService).stopStreamProcessingByConversationId("conversation-5");
		verify(graphService, never()).stopStreamProcessing(anyString());
	}

}
