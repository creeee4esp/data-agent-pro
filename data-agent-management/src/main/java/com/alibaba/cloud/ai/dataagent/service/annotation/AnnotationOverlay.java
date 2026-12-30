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
package com.alibaba.cloud.ai.dataagent.service.annotation;

import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotation;
import com.alibaba.cloud.ai.dataagent.mapper.SchemaAnnotationMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 让补充注释生效（schema annotation spec 6.1、6.2、6.4）：在生成向量文档前，用生效的描述覆盖表和列的
 * description，并把结构变了的注释标为过期。
 */
@Slf4j
@Component
public class AnnotationOverlay {

	/** 文档 metadata 里记录描述来源的键（只在描述来自注释时写入，数据库原注释不写，避免改动已有文档） */
	public static final String DESCRIPTION_SOURCE = "descriptionSource";

	static final String GUESS_MARK = "（推测）";

	private final SchemaAnnotationMapper mapper;

	public AnnotationOverlay(SchemaAnnotationMapper mapper) {
		this.mapper = mapper;
	}

	/**
	 * 覆盖描述。表和列需已读出原注释（description）和列。
	 * @return 描述来自注释的表和列：键是 {@link #key}，值是来源（LLM / MANUAL）
	 */
	public Map<String, String> apply(Integer datasourceId, List<TableInfoBO> tables) {
		List<SchemaAnnotation> annotations;
		try {
			annotations = mapper.selectByDatasource(datasourceId);
		}
		catch (RuntimeException e) {
			// 注释表不可用（例如还没执行升级脚本）不影响同步
			log.warn("Cannot load schema annotations of datasource {}: {}", datasourceId, e.getMessage());
			return Map.of();
		}
		if (annotations.isEmpty()) {
			return Map.of();
		}
		Map<String, SchemaAnnotation> byKey = new HashMap<>();
		for (SchemaAnnotation annotation : annotations) {
			if (!SchemaAnnotation.SCOPE_DATABASE.equals(annotation.getScope())) {
				byKey.put(key(annotation.getTableName(), annotation.getColumnName()), annotation);
			}
		}
		List<Long> stale = new ArrayList<>();
		Map<Long, String> rehash = new HashMap<>();
		Map<String, String> sources = new HashMap<>();
		for (TableInfoBO table : tables) {
			SchemaAnnotation tableAnnotation = byKey.get(key(table.getName(), ""));
			// 先算哈希：哈希基于原始结构，覆盖描述之前算
			String tableHash = AnnotationRules.tableHash(table);
			List<ColumnInfoBO> columns = table.getColumns() == null ? List.of() : table.getColumns();
			Map<String, String> columnHashes = new HashMap<>();
			for (ColumnInfoBO column : columns) {
				columnHashes.put(column.getName(), AnnotationRules.columnHash(table.getName(), column));
			}
			String description = effective(tableAnnotation, table.getName(), table.getDescription(), tableHash, stale,
					rehash);
			if (description != null) {
				table.setDescription(description);
				sources.put(key(table.getName(), ""), tableAnnotation.getSource());
			}
			for (ColumnInfoBO column : columns) {
				SchemaAnnotation columnAnnotation = byKey.get(key(table.getName(), column.getName()));
				String columnDescription = effective(columnAnnotation, column.getName(), column.getDescription(),
						columnHashes.get(column.getName()), stale, rehash);
				if (columnDescription != null) {
					column.setDescription(columnDescription);
					sources.put(key(table.getName(), column.getName()), columnAnnotation.getSource());
				}
			}
		}
		try {
			rehash.forEach(mapper::updateStructureHash);
		}
		catch (RuntimeException e) {
			log.warn("Cannot record structure hash of edited annotations: {}", e.getMessage());
		}
		if (!stale.isEmpty()) {
			try {
				mapper.updateStatusByIds(stale, SchemaAnnotation.STATUS_STALE, LocalDateTime.now());
				log.info("Marked {} schema annotations of datasource {} as stale", stale.size(), datasourceId);
			}
			catch (RuntimeException e) {
				log.warn("Cannot mark stale schema annotations: {}", e.getMessage());
			}
		}
		return sources;
	}

	/**
	 * 生效的描述（spec 6.1）；返回 null 表示保持数据库原注释（或原本就没有描述）。结构变了的注释记入 {@code stale}。
	 */
	static String effective(SchemaAnnotation annotation, String name, String originalComment, String currentHash,
			List<Long> stale, Map<Long, String> rehash) {
		if (annotation == null) {
			return null;
		}
		if (annotation.getStructureHash() == null || annotation.getStructureHash().isEmpty()) {
			// 人工修改过的过期注释：按当前结构生效
			rehash.put(annotation.getId(), currentHash);
			annotation.setStructureHash(currentHash);
		}
		if (!currentHash.equals(annotation.getStructureHash())) {
			if (!SchemaAnnotation.STATUS_STALE.equals(annotation.getStatus())) {
				stale.add(annotation.getId());
			}
			return null;
		}
		if (SchemaAnnotation.STATUS_STALE.equals(annotation.getStatus())) {
			return null;
		}
		if (SchemaAnnotation.SOURCE_MANUAL.equals(annotation.getSource())) {
			return SchemaAnnotation.STATUS_ACCEPTED.equals(annotation.getStatus()) ? text(annotation, false) : null;
		}
		if (!AnnotationRules.commentMissing(name, originalComment)) {
			return null;
		}
		if (SchemaAnnotation.STATUS_ACCEPTED.equals(annotation.getStatus())) {
			return text(annotation, AnnotationRules.LOW.equals(annotation.getConfidence()));
		}
		return null;
	}

	/** 描述 + 推测标记 + 同义词 */
	static String text(SchemaAnnotation annotation, boolean guess) {
		StringBuilder text = new StringBuilder(annotation.getDescription().strip());
		if (guess && !annotation.getDescription().contains("推测")) {
			text.append(GUESS_MARK);
		}
		if (annotation.getSynonyms() != null && !annotation.getSynonyms().isBlank()) {
			text.append("；又称：").append(annotation.getSynonyms().replace(",", "、"));
		}
		return text.toString();
	}

	/** 把描述来源写进表、列文档的 metadata */
	public static void tagSources(List<Document> documents, Map<String, String> sources) {
		if (sources.isEmpty()) {
			return;
		}
		for (Document document : documents) {
			Map<String, Object> metadata = document.getMetadata();
			String key = DocumentMetadataConstant.TABLE.equals(metadata.get(DocumentMetadataConstant.VECTOR_TYPE))
					? key(String.valueOf(metadata.get(DocumentMetadataConstant.NAME)), "")
					: key(String.valueOf(metadata.get(DocumentMetadataConstant.TABLE_NAME)),
							String.valueOf(metadata.get(DocumentMetadataConstant.NAME)));
			String source = sources.get(key);
			if (source != null) {
				metadata.put(DESCRIPTION_SOURCE, source);
			}
		}
	}

	public static String key(String table, String column) {
		return table + "\u0000" + (column == null ? "" : column);
	}

}
