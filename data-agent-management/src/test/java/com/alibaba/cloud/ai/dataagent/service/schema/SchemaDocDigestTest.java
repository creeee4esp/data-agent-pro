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

import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.util.DocumentConverterUtil;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SchemaDocDigestTest {

	private final TableInfoBO table = TableInfoBO.builder()
		.name("orders")
		.description("订单表")
		.primaryKeys(new ArrayList<>(List.of("id")))
		.foreignKey("")
		.build();

	private final ColumnInfoBO column = ColumnInfoBO.builder()
		.name("amount")
		.type("DECIMAL")
		.description("金额")
		.tableName("orders")
		.samples("[\"12.5\"]")
		.build();

	@Test
	void keysIdentifyTablesAndColumns() {
		Document tableDoc = DocumentConverterUtil.convertTableToDocument(7, table);
		Document columnDoc = DocumentConverterUtil.convertColumnToDocument(7, table, column);

		assertThat(SchemaDocDigest.keyOf(tableDoc)).isEqualTo(SchemaDocDigest.Key.table("orders"));
		assertThat(SchemaDocDigest.keyOf(columnDoc)).isEqualTo(SchemaDocDigest.Key.column("orders", "amount"));
		assertThat(SchemaDocDigest.keyOf(new Document("x", Map.of("vectorType", "BUSINESS_TERM")))).isNull();
	}

	@Test
	void samplesDoNotAffectTheMetadataHash() {
		Document withSamples = DocumentConverterUtil.convertColumnToDocument(7, table, column);
		column.setSamples("[\"99\"]");
		Document otherSamples = DocumentConverterUtil.convertColumnToDocument(7, table, column);
		column.setSamples(null);
		Document noSamples = DocumentConverterUtil.convertColumnToDocument(7, table, column);

		String hash = SchemaDocDigest.metaHash(withSamples.getMetadata());
		assertThat(SchemaDocDigest.metaHash(otherSamples.getMetadata())).isEqualTo(hash);
		assertThat(SchemaDocDigest.metaHash(noSamples.getMetadata())).isEqualTo(hash);
	}

	@Test
	void metadataHashIgnoresKeyOrderAndListImplementation() {
		Map<String, Object> a = new HashMap<>(Map.of("name", "orders", "primaryKey", new ArrayList<>(List.of("id"))));
		Map<String, Object> b = new java.util.TreeMap<>(Map.of("primaryKey", List.of("id"), "name", "orders"));
		b.put("distance", 0.3);

		assertThat(SchemaDocDigest.metaHash(a)).isEqualTo(SchemaDocDigest.metaHash(b));
		a.put("primaryKey", List.of("id", "code"));
		assertThat(SchemaDocDigest.metaHash(a)).isNotEqualTo(SchemaDocDigest.metaHash(b));
	}

	@Test
	void tableTextIsEmptyWhenTablesAreStoredAsMetadataOnly() {
		Document tableDoc = DocumentConverterUtil.convertTableToDocument(7, table);
		Document columnDoc = DocumentConverterUtil.convertColumnToDocument(7, table, column);

		assertThat(SchemaDocDigest.storedText(tableDoc, true)).isEqualTo("订单表");
		assertThat(SchemaDocDigest.storedText(tableDoc, false)).isEmpty();
		assertThat(SchemaDocDigest.storedText(columnDoc, false)).startsWith("amount; orders 订单表;");
		// 存在 Elasticsearch 里的表文档 content 为空：和期望的存储文本哈希一致
		assertThat(SchemaDocDigest.textHash(new Document("", tableDoc.getMetadata()), true))
			.isEqualTo(SchemaDocDigest.textHash(tableDoc, false));
	}

	@Test
	void tableCommentIsPartOfEveryColumnText() {
		String before = SchemaDocDigest.textHash(DocumentConverterUtil.convertColumnToDocument(7, table, column), true);
		table.setDescription("销售订单");
		String after = SchemaDocDigest.textHash(DocumentConverterUtil.convertColumnToDocument(7, table, column), true);

		assertThat(after).isNotEqualTo(before);
	}

}
