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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/** 单机持久目录，单个 JVM 写入。只接受 UUID 定位文件，正文校验成功之后才交给读取者。 */
public final class FileRunStore implements RunStore, AutoCloseable {

	private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
		.setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
		.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

	private final Path root;

	private FileChannel owner;

	private java.nio.channels.FileLock lock;

	private final java.util.Set<UUID> dirty = java.util.concurrent.ConcurrentHashMap.newKeySet();

	private final java.util.Set<UUID> failures = java.util.concurrent.ConcurrentHashMap.newKeySet();

	private final java.util.Map<UUID, Long> tails = new java.util.HashMap<>();

	private final java.util.Map<UUID, java.util.Set<UUID>> identities = new java.util.HashMap<>();

	// 保持文件锁直至容器退出，第二个实例只能用只读视图。
	public static FileRunStore managed(Path directory) throws IOException {
		var store = new FileRunStore(directory);
		Files.createDirectories(store.root);
		store.owner = FileChannel.open(regular(store.root.resolve(".writer")), StandardOpenOption.CREATE,
				StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
		try {
			store.lock = store.owner.tryLock();
			if (store.lock == null)
				throw new IOException("Archive already owned");
			return store;
		}
		catch (IOException | RuntimeException e) {
			store.close();
			throw new IOException("Cannot acquire archive writer", e);
		}
	}

	@Override
	public synchronized void close() throws IOException {
		if (owner != null)
			owner.close();
	}

	Path root() {
		return root;
	}

	void fault(UUID run) {
		if (failures.add(run) && owner != null) {
			try {
				writable();
				var flag = Files.createDirectories(directory(run)).resolve(".failed");
				if (Files.notExists(flag))
					write(flag, new byte[] { 1 });
			}
			catch (IOException | RuntimeException unavailable) {
				org.slf4j.LoggerFactory.getLogger(FileRunStore.class)
					.warn("Cannot persist archive failure flag run={}", run);
			}
		}
		dirty.add(run);
	}

	boolean failed(UUID run) {
		return failures.contains(run);
	}

	java.util.Set<UUID> dirty() {
		return dirty;
	}

	private static Path regular(Path file) throws IOException {
		if (Files.isSymbolicLink(file) || (Files.exists(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)
				&& !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)))
			throw new IOException("Unsafe archive entry");
		return file;
	}

	void writable() throws IOException {
		if (owner != null ? !lock.isValid() : Files.exists(root.resolve(".writer")))
			throw new IOException("Not archive writer");
	}

	private static void publish(Path tmp, Path target) throws IOException {
		// 同卷硬链接一次发布，不替换已有文件。中断后残留的 part 由巡检报告。
		Files.createLink(target, tmp);
		Files.delete(tmp);
	}

	private static void write(Path target, byte[] data) throws IOException {
		Path tmp = target.resolveSibling(UUID.randomUUID() + ".part");
		try (var channel = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
			var buffer = ByteBuffer.wrap(data);
			while (buffer.hasRemaining())
				channel.write(buffer);
			channel.force(true);
		}
		publish(tmp, target);
	}

	private static Path checksum(Path file) {
		return file.resolveSibling(file.getFileName() + ".sha256");
	}

	private static byte[] hash(byte[] data) {
		return HexFormat.of().formatHex(digest().digest(data)).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
	}

	public FileRunStore(Path directory) {
		this.root = directory.toAbsolutePath();
	}

	Path directory(UUID id) throws IOException {
		Path path = root.resolve(id.toString());
		if (Files.isSymbolicLink(path)
				|| Files.exists(path) && !path.toRealPath().getParent().equals(root.toRealPath()))
			throw new IOException("Unsafe run path");
		return path;
	}

	@Override
	public synchronized void append(Event event) throws IOException {
		writable();
		Path dir = Files.createDirectories(directory(event.runId()));
		Path file = dir.resolve(String.format(java.util.Locale.ROOT, "%020d.event", event.sequenceNo()));
		byte[] data = JSON.writeValueAsBytes(event);
		if (owner == null) {
			try (var channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
				var buffer = ByteBuffer.wrap(data);
				while (buffer.hasRemaining())
					channel.write(buffer);
				channel.force(true);
			}
			return;
		}
		UUID id = event.runId();
		if (!tails.containsKey(id)) {
			var previous = read(id).events();
			tails.put(id, previous.stream().mapToLong(Event::sequenceNo).max().orElse(0L));
			var known = new HashSet<UUID>();
			previous.forEach(e -> known.add(e.eventId()));
			identities.put(id, known);
		}
		if (Files.exists(file)) {
			if (java.util.Arrays.equals(data, readEvent(file)))
				return;
			throw new IOException("Sequence conflict");
		}
		if (event.sequenceNo() != tails.get(id) + 1 || identities.get(id).contains(event.eventId()))
			throw new IOException("Invalid event order or duplicate");
		if (event.sequenceNo() == 1 && Files.notExists(dir.resolve(".v2")))
			write(dir.resolve(".v2"), new byte[] { 2 });
		byte[] fingerprint = hash(data);
		if (!Files.exists(checksum(file)))
			write(checksum(file), fingerprint);
		else if (!java.util.Arrays.equals(fingerprint, Files.readAllBytes(regular(checksum(file)))))
			throw new IOException("Interrupted event conflict");
		write(file, data);
		identities.get(id).add(event.eventId());
		tails.put(id, event.sequenceNo());
		if ("EXECUTION_ENDED".equals(event.type())) {
			identities.remove(id);
			tails.remove(id);
		}
		dirty.add(id);
	}

	private static byte[] readEvent(Path file) throws IOException {
		if (Files.size(regular(file)) > 1024 * 1024)
			throw new IOException("Invalid event size");
		byte[] data = Files.readAllBytes(file);
		var sha = checksum(file);
		if (Files.exists(sha)
				&& (Files.size(regular(sha)) != 64 || !java.util.Arrays.equals(hash(data), Files.readAllBytes(sha))))
			throw new IOException("Event checksum mismatch");
		return data;
	}

	@Override
	public Payload save(UUID runId, Object data) throws IOException {
		writable();
		UUID id = UUID.randomUUID();
		if (owner != null) {
			var dir = Files.createDirectories(directory(runId));
			var tmp = dir.resolve(id + ".part");
			var ref = new PayloadWriter().write(tmp, id, data);
			publish(tmp, dir.resolve(id + ".json"));
			dirty.add(runId);
			return ref;
		}
		return new PayloadWriter().write(Files.createDirectories(directory(runId)).resolve(id + ".json"), id, data);
	}

	static MessageDigest digest() {
		try {
			return MessageDigest.getInstance("SHA-256");
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	@Override
	public List<UUID> runs() throws IOException {
		if (Files.notExists(root)) {
			return List.of();
		}
		try (var paths = Files.list(root)) {
			return paths.filter(p -> Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
				.map(path -> path.getFileName().toString())
				.filter(name -> name.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
				.map(UUID::fromString)
				.toList();
		}
	}

	@Override
	public History read(UUID runId) throws IOException {
		List<Event> events = new ArrayList<>();
		List<String> issues = new ArrayList<>();
		Path dir = directory(runId);
		if (Files.notExists(dir)) {
			return new History(List.of(), List.of("RUN_NOT_FOUND"));
		}
		var open = new HashSet<UUID>();
		var ids = new HashSet<UUID>();
		long expected = 1;
		try (var paths = Files.list(dir)) {
			for (Path path : paths.filter(p -> p.toString().endsWith(".event")).sorted().toList()) {
				Event event;
				try {
					if (Files.exists(dir.resolve(".v2")) && !Files.exists(checksum(path)))
						issues.add("MISSING_DIGEST:" + path.getFileName());
					event = JSON.readValue(readEvent(path), Event.class);
					if (event == null || event.startTime() == null || event.type() == null
							|| ("EXECUTION_ENDED".equals(event.type()) && event.endTime() == null)
							|| event.eventId() == null || event.status() == null || event.executionId() == null) {
						issues.add("INVALID_EVENT:" + path.getFileName());
						continue;
					}
				}
				catch (IOException | RuntimeException e) {
					issues.add("INVALID_EVENT:" + path.getFileName());
					continue;
				}
				if (!path.getFileName()
					.toString()
					.equals(String.format(java.util.Locale.ROOT, "%020d.event", event.sequenceNo()))
						|| !runId.equals(event.runId()) || event.sequenceNo() != expected || event.writeGap()
						|| !ids.add(event.eventId())
						|| (event.parentEventId() != null && !ids.contains(event.parentEventId()))) {
					issues.add("EVENT_GAP:" + event.sequenceNo());
				}
				expected = event.sequenceNo() + 1;
				events.add(event);
				if (event.interaction() != null) {
					if (event.type().endsWith("_STARTED")) {
						open.add(event.eventId());
					}
					else if (event.type().matches(".*_(COMPLETED|FAILED|CANCELLED|INTERRUPTED|TIMED_OUT|REJECTED)")
							&& !open.remove(event.parentEventId())) {
						issues.add("ORPHAN_INTERACTION_END:" + event.eventId());
					}
				}
				else if (event.node() != null && !"NODE_STATE_MERGED".equals(event.type())) {
					if (event.endTime() == null) {
						open.add(event.node().nodeExecutionId());
					}
					else if (!open.remove(event.node().nodeExecutionId())) {
						issues.add("ORPHAN_NODE_END:" + event.eventId());
					}
				}
				Stream.of(event.input(), event.output(), event.mergedState())
					.filter(java.util.Objects::nonNull)
					.forEach(ref -> check(runId, ref, issues));
			}
		}
		if (events.isEmpty() || !"EXECUTION_ENDED".equals(events.get(events.size() - 1).type()) || !open.isEmpty()) {
			issues.add("UNFINISHED");
		}
		if (failed(runId) || Files.exists(dir.resolve(".failed")))
			issues.add("WRITE_FAILURE");
		return new History(List.copyOf(events), List.copyOf(issues));
	}

	private void check(UUID runId, Payload ref, List<String> issues) {
		if (ref.status() == Capture.FAILED || ref.status() == Capture.PARTIAL) {
			issues.add(ref.status() + ":" + ref.reason());
		}
		if (ref.id() != null) {
			try {
				verify(runId, ref, java.io.OutputStream.nullOutputStream());
			}
			catch (IOException e) {
				issues.add("PAYLOAD_LOST_OR_CHANGED:" + ref.id());
			}
		}
	}

	@Override
	public byte[] load(UUID runId, Payload ref) throws IOException {
		var bytes = new java.io.ByteArrayOutputStream();
		verify(runId, ref, bytes);
		return bytes.toByteArray();
	}

	private void verify(UUID runId, Payload ref, java.io.OutputStream output) throws IOException {
		Path path = regular(directory(runId).resolve(ref.id() + ".json"));
		if (Files.size(path) != ref.bytes() || ref.bytes() > PayloadWriter.LIMIT) {
			throw new IOException("Payload length mismatch");
		}
		try (var in = new DigestInputStream(Files.newInputStream(path, java.nio.file.LinkOption.NOFOLLOW_LINKS),
				digest())) {
			if (in.transferTo(output) != ref.bytes()
					|| !HexFormat.of().formatHex(in.getMessageDigest().digest()).equals(ref.sha256())) {
				throw new IOException("Payload checksum mismatch");
			}
		}
	}

}
