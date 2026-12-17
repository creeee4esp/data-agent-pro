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

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.DigestOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** 仅写结构化值，不调用未知对象的 toString，不序列化客户端、连接或 Publisher。 */
final class PayloadWriter {

	static final long LIMIT = 16L * 1024 * 1024;

	private static final JsonFactory FACTORY = new JsonFactory();

	private static final Pattern TOKEN_COUNT = Pattern.compile(
			"(prompt|completion|total|input|output|reasoning|max|max_completion|cached|prompt_cache_hit|prompt_cache_miss|audio)_tokens");

	private static final Pattern PRIVATE = Pattern.compile(
			"(?i)password|passwd|pwd|secret|api[\\s_-]*key|authorization|credential|session[ _-]*key|archive[ _-]*key|signature|cookie|token|private[\\s_-]*key"
					+ "|reasoning|chain[\\s_-]*of[\\s_-]*thought|thinking|hidden[\\s_-]*reason|jdbc|db[\\s_-]*config"
					+ "|身份证|手机号|密码|密钥|email|phone|mobile|identity_card|id_card|national_id|bank_card|headers|access_key|个人地址|银行卡");

	private static final Pattern SENSITIVE_TEXT = Pattern.compile(
			"(?i)\\bsk-[a-z0-9_-]{6,}|bearer\\s|basic\\s+[a-z0-9+/=]{8,}|jdbc:|://[^\\s/]*@|<think|-----BEGIN [A-Z ]*PRIVATE KEY-----"
					+ "|(?<![\\w.+-])[\\w.+-]{1,64}@[\\w.-]{1,255}\\.[a-z]{2,}|\\b1[3-9]\\d{9}\\b"
					+ "|(?:password|passwd|pwd|secret|api[ _-]*key|authorization|credential|session[ _-]*key|archive[ _-]*key|signature|cookie|private[ _-]*key|token|reasoning[ _-]*content|mobile|phone|email|id_card|national_id|bank_card|银行卡|身份证|手机号|密码|密钥)[\"'\\s]*[:=：]");

	// 先查每条敏感表达式必含的分隔符，避免在大段普通文本的每个字符上运行全部正则。
	private static boolean sensitive(String text) {
		// SQL 表格和嵌套 JSON 字符串可能已丢失字段边界，不能仅匹配 key=value。
		if ((text.indexOf('|') >= 0 || text.contains("\\\"") || text.contains("\\n") || text.indexOf('\n') >= 0)
				&& PRIVATE.matcher(text).find())
			return true;
		if (text.contains("\\u00") && text.contains(":"))
			return true;
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (c == ':' || c == '=' || c == '@' || c == '-' || c == '<' || c == '1' || c == 'b' || c == 'B'
					|| c == '：') {
				return SENSITIVE_TEXT.matcher(text).find();
			}
		}
		return false;
	}

	private final List<String> omissions = new ArrayList<>();

	private void omit(JsonGenerator json) {
		if (omissions.size() < 64) {
			omissions.add(json.getOutputContext().pathAsPointer().toString());
		}
		else if (omissions.size() == 64) {
			omissions.add("MORE_OMISSIONS");
		}
	}

	private boolean redacted;

	private boolean partial;

	private boolean limitExceeded;

	static final class PayloadLimitException extends IOException {

		PayloadLimitException() {
			super("Payload limit exceeded");
		}

	}

	private long size;

	RunStore.Payload write(Path file, UUID id, Object value) throws IOException {
		var digest = FileRunStore.digest();
		try (var channel = FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW)) {
			var out = new DigestOutputStream(Channels.newOutputStream(channel), digest) {
				@Override
				public void write(byte[] bytes, int off, int len) throws IOException {
					if (size + len > LIMIT) {
						throw new PayloadLimitException();
					}
					super.write(bytes, off, len);
					size += len;
				}
			};
			try (var json = FACTORY.createGenerator((OutputStream) out)
				.disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET)) {
				writeValue(json, value, 0);
			}
			channel.force(true);
		}
		var status = partial ? RunStore.Capture.PARTIAL
				: redacted ? RunStore.Capture.REDACTED : RunStore.Capture.COMPLETE;
		return new RunStore.Payload(id, status, size, HexFormat.of().formatHex(digest.digest()),
				limitExceeded ? "PAYLOAD_LIMIT_EXCEEDED" : partial
						? (redacted ? "OMITTED_AND_REDACTED" : "UNSUPPORTED_OR_LIMIT") : redacted ? "POLICY" : null,
				"journal-v2", List.copyOf(omissions));
	}

	private void field(JsonGenerator json, Object key, Object value, int depth) throws IOException {
		if (!(key instanceof String name) || name.length() > 1024 || SENSITIVE_TEXT.matcher(name).find()) {
			omit(json);
			partial = true;
			return;
		}
		json.writeFieldName(name);
		// 只允许协议定义的用量计数，绝不放行 access_token 或推理正文。
		boolean count = TOKEN_COUNT.matcher(name).matches()
				&& (value instanceof Number || value instanceof JsonNode n && n.isIntegralNumber());
		boolean config = "thinking".equals(name) && value instanceof JsonNode n && n.size() == 1
				&& ("enabled".equals(n.path("type").asText()) || "disabled".equals(n.path("type").asText()));
		boolean details = ("prompt_tokens_details".equals(name) || "completion_tokens_details".equals(name))
				&& value instanceof JsonNode n && n.isObject();
		if (!count && !config && !details && PRIVATE.matcher(name).find()) {
			omit(json);
			redacted = true;
			json.writeNull();
		}
		else {
			writeValue(json, value, depth + 1);
		}
	}

	private void writeValue(JsonGenerator json, Object value, int depth) throws IOException {
		if (depth > 48 || value instanceof byte[] || value instanceof char[]) {
			omit(json);
			partial = true;
			json.writeNull();
		}
		else if (value == null) {
			json.writeNull();
		}
		else if (value instanceof String text) {
			if (text.length() > LIMIT) {
				limitExceeded = true;
				omit(json);
				partial = true;
				json.writeNull();
			}
			else if (sensitive(text)) {
				omit(json);
				redacted = true;
				json.writeNull();
			}
			else {
				json.writeString(text);
			}
		}
		else if (value instanceof Boolean flag) {
			json.writeBoolean(flag);
		}
		else if (value instanceof Integer || value instanceof Long || value instanceof Byte || value instanceof Short
				|| value instanceof BigInteger || value instanceof BigDecimal
				|| value instanceof Double d && Double.isFinite(d) || value instanceof Float f && Float.isFinite(f)) {
			json.writeNumber(value.toString());
		}
		else if (value instanceof Enum<?> e) {
			json.writeString(e.name());
		}
		else if (value instanceof Map<?, ?> map) {
			json.writeStartObject();
			for (var entry : map.entrySet()) {
				field(json, entry.getKey(), entry.getValue(), depth);
			}
			json.writeEndObject();
		}
		else if (value instanceof JsonNode node && node.isObject()) {
			json.writeStartObject();
			var fields = node.fields();
			while (fields.hasNext()) {
				var entry = fields.next();
				field(json, entry.getKey(), entry.getValue(), depth);
			}
			json.writeEndObject();
		}
		else if (value instanceof Collection<?> || value instanceof JsonNode n && n.isArray()) {
			json.writeStartArray();
			for (Object item : (Iterable<?>) value) {
				writeValue(json, item, depth + 1);
			}
			json.writeEndArray();
		}
		else if (value instanceof JsonNode n && (n.isTextual() || n.isNull() || n.isBoolean() || n.isNumber())) {
			writeValue(json, n.isNumber() ? n.numberValue() : n.isBoolean() ? n.booleanValue() : n.textValue(),
					depth + 1);
		}
		else if (value.getClass().isArray()) {
			json.writeStartArray();
			for (int i = 0; i < Array.getLength(value); i++) {
				writeValue(json, Array.get(value, i), depth + 1);
			}
			json.writeEndArray();
		}
		else if (value instanceof org.springframework.ai.document.Document document) {
			json.writeStartObject();
			field(json, "id", document.getId(), depth);
			field(json, "text", document.getText(), depth);
			field(json, "metadata", document.getMetadata(), depth);
			field(json, "score", document.getScore(), depth);
			json.writeEndObject();
			if (document.getMedia() != null) {
				omit(json);
				partial = true;
			}
		}
		else if (value.getClass().getPackageName().startsWith("com.alibaba.cloud.ai.dataagent.dto")) {
			json.writeStartObject();
			for (var property : org.springframework.beans.BeanUtils.getPropertyDescriptors(value.getClass())) {
				if (!"class".equals(property.getName()) && property.getReadMethod() != null) {
					try {
						field(json, property.getName(), property.getReadMethod().invoke(value), depth);
					}
					catch (ReflectiveOperationException ex) {
						throw new IOException("DTO read failed", ex);
					}
				}
			}
			json.writeEndObject();
		}
		else {
			omit(json);
			partial = true;
			json.writeNull();
		}
	}

}
