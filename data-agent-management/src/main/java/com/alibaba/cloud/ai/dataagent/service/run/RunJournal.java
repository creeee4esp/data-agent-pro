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

import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Capture;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Event;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Node;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Payload;
import com.alibaba.cloud.ai.dataagent.service.run.RunStore.Status;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;

/** 持久化与 OTel 采样独立。每个执行段串行分配事件序号，不在图状态中保存服务或可变上下文。 */
@Component
@Slf4j
public class RunJournal implements AutoCloseable {

	private static final String SEGMENT = "data_agent.execution_id";

	private static final ContextKey<Identity> KEY = ContextKey.named("data-agent-execution");

	private final RunStore store;

	private final boolean interactions;

	private DataAgentProperties settings;

	@org.springframework.beans.factory.annotation.Value("${spring.ai.alibaba.data-agent.schema-linking.mode:unknown}")
	private String linking = "unknown";

	@jakarta.annotation.PreDestroy
	public void close() throws IOException {
		if (store instanceof FileRunStore files)
			files.close();
	}

	public boolean running(UUID run) {
		return active.values().stream().anyMatch(e -> e.runId.equals(run));
	}

	private final Map<UUID, Execution> active = new ConcurrentHashMap<>();

	@Autowired
	public RunJournal(DataAgentProperties properties) {
		var config = properties.getRunRecording();
		this.interactions = config.isEnabled() && config.isInteractionsEnabled();
		settings = properties;
		FileRunStore files = null;
		if (config.isEnabled()) {
			try {
				Path path = Path.of(config.getDirectory());
				files = config.isManaged() ? FileRunStore.managed(path) : new FileRunStore(path);
			}
			catch (IOException | RuntimeException error) {
				log.error("Run recording unavailable: {}", error.getClass().getSimpleName());
			}
		}
		this.store = files;
	}

	public RunJournal(RunStore store) {
		this.store = store;
		this.interactions = false;
	}

	public boolean interactionsEnabled() {
		return enabled() && interactions;
	}

	// 后台摘要、索引及外部 MCP 没有图节点，单独归档，不借用在线任务的节点身份。
	public Recorder recorder(Context context, String source) {
		Identity owner = identity(context);
		Execution execution = owner == null ? null : active.get(owner.executionId());
		boolean detached = execution == null;
		if (detached) {
			execution = start(UUID.randomUUID().toString(), false, source, null, Map.of("source", source));
			owner = identity(execution.context(context));
		}
		return new Recorder(execution, owner, detached);
	}

	public record Recorder(Execution execution, Identity owner, boolean detached) {

		public UUID write(String type, UUID parent, RunStore.Interaction detail, Status status, Instant start,
				Long elapsed, Object input, Object output, Throwable failure) {
			synchronized (execution) {
				UUID event = UUID.randomUUID();
				if (execution.ended) {
					execution.markIncomplete();
					log.warn("Late interaction run={} type={}", owner.runId(), type);
					return event;
				}
				Instant end = elapsed == null ? null : Instant.now();
				Payload in = input == null ? null : execution.save(input);
				Payload out = output == null ? null : execution.save(output);
				return execution.append(new Event(owner.runId(), owner.executionId(), execution.trace, event,
						parent == null ? owner.eventId() : parent, ++execution.sequence, type, status,
						execution.workflow, start, end, elapsed, owner.node(), in, out, null,
						failure == null ? null : failure.getClass().getName(), execution.gap, detail));
			}
		}

		public void close(Status status, Throwable error) {
			if (detached) {
				execution.finish(status, error, null);
			}
		}
	}

	public boolean enabled() {
		return store != null;
	}

	public RunStore store() {
		return store;
	}

	public record Identity(UUID runId, UUID executionId, Node node, UUID eventId) {
	}

	public static Identity identity(Context context) {
		return context.get(KEY);
	}

	public Execution lookup(RunnableConfig config) {
		return config.metadata(SEGMENT).filter(UUID.class::isInstance).map(active::get).orElse(null);
	}

	public static UUID runId(String thread) {
		return UUID.nameUUIDFromBytes(("agent-run:v1:" + thread).getBytes(StandardCharsets.UTF_8));
	}

	public Execution start(String thread, boolean resume, String workflow, Span root, Object request) {
		return start(thread, resume, workflow, root, request, null, null);
	}

	public Execution start(String thread, boolean resume, String workflow, Span root, Object request, String agent,
			String session) {
		if (!enabled()) {
			return null;
		}
		var execution = new Execution(runId(thread), workflow, root);
		execution.open(resume, request, agent, session);
		active.put(execution.id, execution);
		return execution;
	}

	public static Status failure(Throwable error) {
		Throwable cause = error;
		// 外部异常链可能形成环，限制解包深度，避免阻塞收尾。
		for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
			if (cause instanceof TimeoutException || cause instanceof java.net.SocketTimeoutException) {
				return Status.TIMED_OUT;
			}
			if (cause instanceof InterruptedException) {
				return Status.INTERRUPTED;
			}
			if (cause instanceof CancellationException) {
				return Status.CANCELLED;
			}
		}
		return Status.FAILED;
	}

	public final class Execution {

		private final UUID runId;

		private final UUID id = UUID.randomUUID();

		private final String workflow;

		private final String trace;

		private final Instant start = Instant.now();

		private final long clock = System.nanoTime();

		private final Map<String, Integer> attempts = new HashMap<>();

		private final Map<UUID, Visit> visits = new HashMap<>();

		// Graph.after 没有节点实例 ID，只在唯一串行访问已结束且尚未进入下一节点时接受快照。
		private Visit serial;

		private UUID finishedEvent;

		private UUID segment;

		private long sequence;

		private boolean gap;

		private boolean ended;

		private Execution(UUID runId, String workflow, Span root) {
			this.runId = runId;
			this.workflow = workflow;
			this.trace = link(root);
		}

		private void markIncomplete() {
			gap = true;
			if (store instanceof FileRunStore files)
				files.fault(runId);
		}

		private String link(Span root) {
			try {
				if (root != null && root.getSpanContext().isValid()) {
					root.setAttribute("data_agent.run_id", runId.toString());
					root.setAttribute(SEGMENT, id.toString());
					return root.getSpanContext().getTraceId();
				}
			}
			catch (RuntimeException failure) {
				failedWrite(failure);
			}
			return null;
		}

		private void open(boolean resume, Object request, String agent, String session) {
			UUID previous = null;
			if (resume) {
				try {
					var history = store.read(runId);
					for (Event event : history.events()) {
						sequence = Math.max(sequence, event.sequenceNo());
						previous = event.eventId();
						if (event.node() != null) {
							attempts.merge(event.node().nodeId(), event.node().attempt(), Math::max);
						}
					}
					gap |= previous == null
							|| history.events().get(history.events().size() - 1).status() != Status.WAITING_FOR_USER;
				}
				catch (IOException | RuntimeException e) {
					failedWrite(e);
				}
			}
			else {
				previous = emit("RUN_CREATED", null, Status.RUNNING, null, null, null, null);
			}
			UUID started = emit(resume ? "RUN_RESUMED" : "RUN_STARTED", previous, Status.RUNNING, null, save(request),
					null, null);
			Payload profile = null;
			if (settings != null && settings.getRunRecording().isManaged()) {
				try {
					profile = save(RunProfile.snapshot(settings, workflow, agent, session, linking));
				}
				catch (RuntimeException error) {
					failedWrite(error);
				}
			}
			segment = emit("EXECUTION_STARTED", started, Status.RUNNING, null, profile, null, null);
		}

		public RunnableConfig attach(RunnableConfig config) {
			return RunnableConfig.builder(config).addMetadata(SEGMENT, id).build();
		}

		public Context context(Context parent) {
			return parent.with(KEY, new Identity(runId, id, null, segment));
		}

		public synchronized void disconnected() {
			if (!ended) {
				emit("CLIENT_DISCONNECTED", segment, Status.RUNNING, null, null, null, null);
			}
		}

		public synchronized Visit enter(String nodeId, String name, Map<String, Object> input) {
			if (ended) {
				return null;
			}
			Identity caller = identity(Context.current());
			Node parent = caller != null && id.equals(caller.executionId()) ? caller.node() : null;
			var node = new Node(UUID.randomUUID(), nodeId, name, attempts.merge(nodeId, 1, Integer::sum),
					parent == null ? null : parent.nodeId(), parent == null ? null : parent.nodeExecutionId());
			var visit = new Visit(node, Instant.now(), System.nanoTime());
			visit.event = emit("NODE_STARTED", parent == null ? segment : caller.eventId(), Status.RUNNING, visit,
					save(input), null, null);
			serial = visits.isEmpty() ? visit : null;
			finishedEvent = null;
			visits.put(node.nodeExecutionId(), visit);
			return visit;
		}

		public synchronized void merged(String nodeId, Map<String, Object> state) {
			if (settings == null || !settings.getRunRecording().isManaged() || ended || serial == null
					|| finishedEvent == null || !serial.node.nodeId().equals(nodeId) || !visits.isEmpty())
				return;
			var event = new Event(runId, id, trace, UUID.randomUUID(), finishedEvent, ++sequence, "NODE_STATE_MERGED",
					Status.COMPLETED, workflow, Instant.now(), null, null, serial.node, null, null, save(state), null,
					gap, null);
			append(event);
			serial = null;
		}

		public synchronized void finish(Status status, Throwable error, Object answer) {
			if (ended) {
				return;
			}
			for (Visit visit : List.copyOf(visits.values())) {
				visit.end(status == Status.COMPLETED || status == Status.WAITING_FOR_USER ? Status.INTERRUPTED : status,
						error, null);
			}
			ended = true;
			active.remove(id, this);
			emit("EXECUTION_ENDED", segment, status, null, null,
					answer == null ? Payload.absent("NO_FINAL_ANSWER") : save(answer), error);
		}

		private Payload save(Object data) {
			try {
				return store.save(runId, data);
			}
			catch (IOException | RuntimeException e) {
				failedWrite(e);
				return new Payload(null, Capture.FAILED, 0, null, e.getClass().getSimpleName());
			}
		}

		private void failedWrite(Exception error) {
			markIncomplete();
			log.warn("Incomplete run archive run={} execution={} cause={}", runId, id,
					error.getClass().getSimpleName());
		}

		private UUID emit(String type, UUID parent, Status status, Visit visit, Payload input, Payload output,
				Throwable error) {
			UUID event = UUID.randomUUID();
			boolean terminal = status != Status.RUNNING;
			var record = new Event(runId, id, trace, event, parent, ++sequence, type, status, workflow,
					visit == null ? terminal ? start : Instant.now() : visit.time, terminal ? Instant.now() : null,
					terminal ? System.nanoTime() - (visit == null ? clock : visit.clock) : null,
					visit == null ? null : visit.node, input, output,
					visit != null && terminal
							? Payload.absent(settings != null && settings.getRunRecording().isManaged()
									? "SEPARATE_IF_OBSERVED" : "NO_REDUCER_HOOK")
							: null,
					error == null ? null : error.getClass().getName(), gap, null);
			return append(record);
		}

		private UUID append(Event record) {
			try {
				store.append(record);
			}
			catch (IOException | RuntimeException e) {
				failedWrite(e);
			}
			return record.eventId();
		}

		public final class Visit {

			private final Node node;

			private final Instant time;

			private final long clock;

			private UUID event;

			private Visit(Node node, Instant time, long clock) {
				this.node = node;
				this.time = time;
				this.clock = clock;
			}

			public Context context(Context parent) {
				return parent.with(KEY, new Identity(runId, id, node, event));
			}

			public void end(Status status, Throwable error, Object delta) {
				synchronized (Execution.this) {
					if (visits.remove(node.nodeExecutionId()) != null) {
						UUID end = emit("NODE_ENDED", event, status, this, null,
								delta == null ? Payload.absent("NO_RESULT") : save(delta), error);
						if (serial == this && status == Status.COMPLETED)
							finishedEvent = end;
					}
				}
			}

		}

	}

}
