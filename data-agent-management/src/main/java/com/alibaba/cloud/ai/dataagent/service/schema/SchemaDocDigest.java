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
package com.alibaba.cloud.ai.dataagent.service.schema;

import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.ai.document.Document;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 表、列文档的身份和哈希（incremental sync spec 第 3 节）。从数据库结构生成的文档和从向量库读出的文档用同一套规则计算，结果才能比较。
 */
public final class SchemaDocDigest {

	/** 不参与比较的 metadata：样本值天天在变（R4）；distance 是检索结果附带的 */
	static final Set<String> NON_STRUCTURAL_KEYS = Set.of("samples", "distance");

	private static final ObjectMapper CANONICAL = new ObjectMapper()
		.configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

	private SchemaDocDigest() {
	}

	/**
	 * 文档身份：表文档是（TABLE, 表名, ""），列文档是（COLUMN, 表名, 列名）。
	 */
	public record Key(String docType, String tableName, String columnName) {

		public Key {
			Objects.requireNonNull(docType);
			Objects.requireNonNull(tableName);
			columnName = columnName == null ? "" : columnName;
		}

		public static Key table(String tableName) {
			return new Key(DocumentMetadataConstant.TABLE, tableName, "");
		}

		public static Key column(String tableName, String columnName) {
			return new Key(DocumentMetadataConstant.COLUMN, tableName, columnName);
		}

		public boolean isColumn() {
			return DocumentMetadataConstant.COLUMN.equals(docType);
		}

	}

	/** 文档的身份；不是表、列文档或缺少名字时返回 null。 */
	public static Key keyOf(Document document) {
		Map<String, Object> metadata = document.getMetadata();
		Object type = metadata.get(DocumentMetadataConstant.VECTOR_TYPE);
		Object name = metadata.get(DocumentMetadataConstant.NAME);
		if (name == null || String.valueOf(name).isEmpty()) {
			return null;
		}
		if (DocumentMetadataConstant.TABLE.equals(type)) {
			return Key.table(String.valueOf(name));
		}
		Object table = metadata.get(DocumentMetadataConstant.TABLE_NAME);
		if (DocumentMetadataConstant.COLUMN.equals(type) && table != null && !String.valueOf(table).isEmpty()) {
			return Key.column(String.valueOf(table), String.valueOf(name));
		}
		return null;
	}

	/**
	 * 向量库里实际存的文本。agentic 模式下表文档只存 metadata，文本为空。
	 * @param storesTableText 表文档是否存文本（{@code AgentVectorStoreService#storesTableText}）
	 */
	public static String storedText(Document document, boolean storesTableText) {
		if (!storesTableText && DocumentMetadataConstant.TABLE
			.equals(document.getMetadata().get(DocumentMetadataConstant.VECTOR_TYPE))) {
			return "";
		}
		return document.getText() == null ? "" : document.getText();
	}

	public static String textHash(Document document, boolean storesTableText) {
		return sha256(storedText(document, storesTableText));
	}

	/** 结构 metadata：去掉样本值和检索附带的键，去掉值为空的键。 */
	public static Map<String, Object> structuralMetadata(Map<String, Object> metadata) {
		Map<String, Object> result = new TreeMap<>();
		for (Map.Entry<String, Object> entry : metadata.entrySet()) {
			if (entry.getValue() != null && !NON_STRUCTURAL_KEYS.contains(entry.getKey())) {
				result.put(entry.getKey(), entry.getValue());
			}
		}
		return result;
	}

	public static String metaHash(Map<String, Object> metadata) {
		try {
			return sha256(CANONICAL.writeValueAsString(normalize(structuralMetadata(metadata))));
		}
		catch (JsonProcessingException e) {
			throw new IllegalStateException("Cannot serialize document metadata", e);
		}
	}

	/**
	 * 增量写入的文档 ID：由数据源、身份和文本哈希决定。同一内容重试时写到同一个 ID，不会产生重复文档。
	 */
	public static String documentId(Integer datasourceId, Key key, String textHash) {
		String name = "schema-doc:" + datasourceId + ":" + key.docType() + ":" + key.tableName() + ":"
				+ key.columnName() + ":" + textHash;
		return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString();
	}

	static String sha256(String text) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** 向量库读出的 metadata 和新生成的类型可能不同（List 实现、嵌套 Map），统一成可比较的形式。 */
	@SuppressWarnings("unchecked")
	private static Object normalize(Object value) {
		if (value instanceof Map<?, ?> map) {
			Map<String, Object> sorted = new TreeMap<>();
			for (Map.Entry<?, ?> entry : map.entrySet()) {
				if (entry.getValue() != null) {
					sorted.put(String.valueOf(entry.getKey()), normalize(entry.getValue()));
				}
			}
			return sorted;
		}
		if (value instanceof List<?> list) {
			return list.stream().map(SchemaDocDigest::normalize).toList();
		}
		return value;
	}

}
