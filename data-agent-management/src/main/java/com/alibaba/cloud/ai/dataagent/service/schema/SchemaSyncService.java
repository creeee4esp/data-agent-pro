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

import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.connector.DbQueryParameter;
import com.alibaba.cloud.ai.dataagent.connector.accessor.Accessor;
import com.alibaba.cloud.ai.dataagent.connector.accessor.AccessorFactory;
import com.alibaba.cloud.ai.dataagent.constant.Constant;
import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.dto.ModelConfigDTO;
import com.alibaba.cloud.ai.dataagent.dto.datasource.SchemaInitRequest;
import com.alibaba.cloud.ai.dataagent.entity.SchemaDocSnapshot;
import com.alibaba.cloud.ai.dataagent.enums.ModelType;
import com.alibaba.cloud.ai.dataagent.mapper.SchemaDocSnapshotMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.ModelConfigDataService;
import com.alibaba.cloud.ai.dataagent.service.annotation.AnnotationOverlay;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaDocDigest.Key;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

import static com.alibaba.cloud.ai.dataagent.util.DocumentConverterUtil.convertColumnsToDocuments;
import static com.alibaba.cloud.ai.dataagent.util.DocumentConverterUtil.convertTablesToDocuments;

/**
 * 数据源向量的同步（docs/specs/2026-12-30-schema-incremental-sync-spec.md）。
 * <ul>
 * <li>{@link #incremental}：和结构快照比较，只写入新增、文本变化的文档，只改 metadata 变化的文档，删除消失的文档；</li>
 * <li>{@link #full}：全量重建，然后重写快照。</li>
 * </ul>
 * 调用方（{@link SchemaInitJobService}）保证一个数据源同一时间只有一个同步在执行。
 */
@Slf4j
@Service
public class SchemaSyncService {

	/** 读列时每批的表数（也是读表阶段汇报进度的粒度） */
	static final int COLUMN_READ_BATCH = 500;

	/** 写入阶段每批最多的表数 */
	static final int TABLES_PER_BATCH = 100;

	/** 快照表每次插入、删除的行数 */
	static final int SNAPSHOT_BATCH = 500;

	static final String MODEL_CHANGED_MESSAGE = "Embedding 模型已更换，增量同步会混用新旧向量，请全量重建";

	static final String NO_TABLES_MESSAGE = "没有读到任何选中的表，未做任何修改";

	private final SchemaService schemaService;

	private final AccessorFactory accessorFactory;

	private final TableMetadataService tableMetadataService;

	private final AgentVectorStoreService vectorStoreService;

	private final SchemaDocSnapshotMapper snapshotMapper;

	private final ModelConfigDataService modelConfigDataService;

	private final DataAgentProperties properties;

	private final TransactionTemplate transactionTemplate;

	private final AnnotationOverlay annotationOverlay;

	public SchemaSyncService(SchemaService schemaService, AccessorFactory accessorFactory,
			TableMetadataService tableMetadataService, AgentVectorStoreService vectorStoreService,
			SchemaDocSnapshotMapper snapshotMapper, ModelConfigDataService modelConfigDataService,
			DataAgentProperties properties, PlatformTransactionManager transactionManager,
			AnnotationOverlay annotationOverlay) {
		this.schemaService = schemaService;
		this.accessorFactory = accessorFactory;
		this.tableMetadataService = tableMetadataService;
		this.vectorStoreService = vectorStoreService;
		this.snapshotMapper = snapshotMapper;
		this.modelConfigDataService = modelConfigDataService;
		this.properties = properties;
		this.transactionTemplate = new TransactionTemplate(transactionManager);
		this.annotationOverlay = annotationOverlay;
	}

	/** 一次同步处理的文档数 */
	public record SyncResult(int added, int reembedded, int metaUpdated, int deleted) {

		public static final SyncResult NONE = new SyncResult(0, 0, 0, 0);

	}

	/** 全量重建：重新生成全部文档、整体替换，然后用实际写入的文档重写快照（spec 第 6 节）。 */
	public SyncResult full(Integer datasourceId, SchemaInitRequest request, SchemaInitProgress progress)
			throws Exception {
		String model = currentModel();
		List<Document> written = schemaService.initialize(datasourceId, request, progress);
		boolean storesTableText = vectorStoreService.storesTableText();
		LocalDateTime now = LocalDateTime.now();
		List<SchemaDocSnapshot> rows = new ArrayList<>();
		for (Document document : written) {
			Key key = SchemaDocDigest.keyOf(document);
			if (key != null) {
				rows.add(row(datasourceId, key, document.getId(), SchemaDocDigest.textHash(document, storesTableText),
						SchemaDocDigest.metaHash(document.getMetadata()), model, now));
			}
		}
		transactionTemplate.executeWithoutResult(status -> {
			snapshotMapper.deleteByDatasource(datasourceId);
			insertRows(rows);
		});
		log.info("Full rebuild of datasource {} wrote {} documents", datasourceId, written.size());
		return new SyncResult(written.size(), 0, 0, 0);
	}

	/** 增量同步（spec 第 5 节）。 */
	public SyncResult incremental(Integer datasourceId, SchemaInitRequest request, SchemaInitProgress progress)
			throws Exception {
		String model = currentModel();
		boolean storesTableText = vectorStoreService.storesTableText();
		DbConfigBO config = request.getDbConfig();
		Accessor accessor = accessorFactory.getAccessorByDbConfig(config);

		// 5.1 读取当前结构
		DbQueryParameter dqp = DbQueryParameter.from(config)
			.setSchema(config.getSchema())
			.setTables(request.getTables());
		Map<String, List<String>> foreignKeyMap = SchemaServiceImpl
			.buildForeignKeyMap(accessor.showForeignKeys(config, dqp));
		List<TableInfoBO> tables = accessor.fetchTables(config, dqp);
		if (tables.isEmpty()) {
			throw new IllegalStateException(NO_TABLES_MESSAGE);
		}
		progress.reading(tables.size());
		Map<String, List<ColumnInfoBO>> columnsByTable = readColumns(accessor, config, tables, progress);
		tableMetadataService.applyStructure(tables, columnsByTable, foreignKeyMap);
		// 用生效的补充注释覆盖描述（schema annotation spec 6.2），文本变了的文档会被重算
		Map<String, String> descriptionSources = annotationOverlay.apply(datasourceId, tables);
		Map<Key, Expected> expected = expectedDocuments(datasourceId, tables, storesTableText, descriptionSources);

		// 5.2 快照
		Map<Key, SchemaDocSnapshot> snapshot = loadSnapshot(datasourceId, storesTableText, model);
		for (SchemaDocSnapshot row : snapshot.values()) {
			if (!model.equals(row.getEmbeddingModel())) {
				throw new IllegalStateException(MODEL_CHANGED_MESSAGE);
			}
		}

		// 5.3 比较
		boolean mergeSupported = vectorStoreService.supportsMetadataUpdate();
		Map<String, List<Change>> changesByTable = new TreeMap<>();
		int added = 0;
		int reembedded = 0;
		int metaUpdated = 0;
		for (Expected doc : expected.values()) {
			SchemaDocSnapshot row = snapshot.remove(doc.key());
			Kind kind;
			if (row == null) {
				kind = Kind.ADD;
				added++;
			}
			else if (!row.getTextHash().equals(doc.textHash())) {
				kind = Kind.REEMBED;
				reembedded++;
			}
			else if (!row.getMetaHash().equals(doc.metaHash())) {
				// 不支持只改 metadata 的向量库（Milvus）重新写入整个文档
				kind = mergeSupported ? Kind.META : Kind.REEMBED;
				if (mergeSupported) {
					metaUpdated++;
				}
				else {
					reembedded++;
				}
			}
			else {
				continue;
			}
			changesByTable.computeIfAbsent(doc.key().tableName(), k -> new ArrayList<>())
				.add(new Change(kind, doc, row));
		}
		List<SchemaDocSnapshot> removed = new ArrayList<>(snapshot.values());
		int total = added + reembedded + metaUpdated + removed.size();
		progress.writing(total);
		if (total == 0) {
			log.info("Datasource {} is in sync; nothing to do", datasourceId);
			return SyncResult.NONE;
		}
		log.info("Syncing datasource {}: {} added, {} re-embedded, {} metadata updates, {} deleted", datasourceId,
				added, reembedded, metaUpdated, removed.size());

		// 5.4 应用：先写入和更新，最后删除
		Map<String, TableInfoBO> tableByName = new HashMap<>();
		for (TableInfoBO table : tables) {
			tableByName.put(table.getName(), table);
		}
		int writeBatch = Math.max(1, properties.getVectorStore().getWriteBatchSize());
		List<String> batchTables = new ArrayList<>();
		int batchEmbeds = 0;
		for (Map.Entry<String, List<Change>> entry : changesByTable.entrySet()) {
			batchTables.add(entry.getKey());
			batchEmbeds += (int) entry.getValue().stream().filter(c -> c.kind() != Kind.META).count();
			if (batchTables.size() >= TABLES_PER_BATCH || batchEmbeds >= writeBatch) {
				applyBatch(datasourceId, config, model, batchTables, changesByTable, tableByName, progress);
				batchTables = new ArrayList<>();
				batchEmbeds = 0;
			}
		}
		if (!batchTables.isEmpty()) {
			applyBatch(datasourceId, config, model, batchTables, changesByTable, tableByName, progress);
		}
		for (int from = 0; from < removed.size(); from += SNAPSHOT_BATCH) {
			List<SchemaDocSnapshot> chunk = removed.subList(from, Math.min(removed.size(), from + SNAPSHOT_BATCH));
			vectorStoreService.deleteDocumentsByIds(chunk.stream().map(SchemaDocSnapshot::getDocId).toList());
			snapshotMapper.deleteByIds(chunk.stream().map(SchemaDocSnapshot::getId).toList());
			progress.docsWritten(chunk.size());
		}
		return new SyncResult(added, reembedded, metaUpdated, removed.size());
	}

	/** 删除这个数据源的全部表、列向量和快照（删除数据源时调用）。 */
	public void deleteAll(Integer datasourceId) {
		Map<String, Object> metadata = new HashMap<>();
		metadata.put(Constant.DATASOURCE_ID, datasourceId.toString());
		metadata.put(DocumentMetadataConstant.VECTOR_TYPE, DocumentMetadataConstant.COLUMN);
		vectorStoreService.deleteDocumentsByMetadata(metadata);
		metadata.put(DocumentMetadataConstant.VECTOR_TYPE, DocumentMetadataConstant.TABLE);
		vectorStoreService.deleteDocumentsByMetadata(metadata);
		snapshotMapper.deleteByDatasource(datasourceId);
	}

	/** 当前启用的 Embedding 模型，作为快照里的模型标识。 */
	String currentModel() {
		ModelConfigDTO active = modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING);
		if (active == null) {
			throw new IllegalStateException("没有启用的 Embedding 模型，无法生成向量");
		}
		return String.join("|", Objects.toString(active.getProvider(), ""), Objects.toString(active.getBaseUrl(), ""),
				Objects.toString(active.getModelName(), ""), Objects.toString(active.getEmbeddingsPath(), ""));
	}

	private Map<String, List<ColumnInfoBO>> readColumns(Accessor accessor, DbConfigBO config, List<TableInfoBO> tables,
			SchemaInitProgress progress) throws Exception {
		List<String> names = tables.stream().map(TableInfoBO::getName).toList();
		Map<String, List<ColumnInfoBO>> result = new HashMap<>();
		for (int from = 0; from < names.size(); from += COLUMN_READ_BATCH) {
			List<String> chunk = names.subList(from, Math.min(names.size(), from + COLUMN_READ_BATCH));
			DbQueryParameter param = DbQueryParameter.from(config)
				.setSchema(config.getSchema())
				.setTables(new ArrayList<>(chunk));
			result.putAll(accessor.showColumnsOfTables(config, param));
			for (int i = 0; i < chunk.size(); i++) {
				progress.tableRead();
			}
		}
		return result;
	}

	/** 按当前结构生成的文档（不含样本值），按身份索引。 */
	private Map<Key, Expected> expectedDocuments(Integer datasourceId, List<TableInfoBO> tables,
			boolean storesTableText, Map<String, String> descriptionSources) {
		List<Document> tableDocs = convertTablesToDocuments(datasourceId, tables);
		List<Document> columnDocs = convertColumnsToDocuments(datasourceId, tables);
		SchemaServiceImpl.applyFamilies(tables, tableDocs, columnDocs);
		AnnotationOverlay.tagSources(tableDocs, descriptionSources);
		AnnotationOverlay.tagSources(columnDocs, descriptionSources);
		Map<String, ColumnInfoBO> columnInfo = new HashMap<>();
		for (TableInfoBO table : tables) {
			for (ColumnInfoBO column : table.getColumns()) {
				columnInfo.put(table.getName() + "\u0000" + column.getName(), column);
			}
		}
		Map<Key, Expected> result = new LinkedHashMap<>();
		for (Document doc : tableDocs) {
			Key key = SchemaDocDigest.keyOf(doc);
			result.put(key, new Expected(key, doc, null, SchemaDocDigest.textHash(doc, storesTableText),
					SchemaDocDigest.metaHash(doc.getMetadata())));
		}
		for (Document doc : columnDocs) {
			Key key = SchemaDocDigest.keyOf(doc);
			result.put(key, new Expected(key, doc, columnInfo.get(key.tableName() + "\u0000" + key.columnName()),
					SchemaDocDigest.textHash(doc, storesTableText), SchemaDocDigest.metaHash(doc.getMetadata())));
		}
		return result;
	}

	/** 读出快照；没有快照时从向量库里已有的文档生成（spec 5.2）。 */
	private Map<Key, SchemaDocSnapshot> loadSnapshot(Integer datasourceId, boolean storesTableText, String model) {
		List<SchemaDocSnapshot> rows = snapshotMapper.selectByDatasource(datasourceId);
		if (rows.isEmpty()) {
			rows = bootstrapSnapshot(datasourceId, storesTableText, model);
		}
		Map<Key, SchemaDocSnapshot> result = new HashMap<>();
		for (SchemaDocSnapshot row : rows) {
			result.put(new Key(row.getDocType(), row.getTableName(), row.getColumnName()), row);
		}
		return result;
	}

	private List<SchemaDocSnapshot> bootstrapSnapshot(Integer datasourceId, boolean storesTableText, String model) {
		FilterExpressionBuilder b = new FilterExpressionBuilder();
		Filter.Expression filter = b
			.and(b.eq(Constant.DATASOURCE_ID, datasourceId.toString()), b.in(DocumentMetadataConstant.VECTOR_TYPE,
					DocumentMetadataConstant.TABLE, DocumentMetadataConstant.COLUMN))
			.build();
		List<Document> existing = vectorStoreService.getAllDocumentsByFilter(filter);
		if (existing.isEmpty()) {
			return List.of();
		}
		LocalDateTime now = LocalDateTime.now();
		Set<Key> seen = new HashSet<>();
		List<SchemaDocSnapshot> rows = new ArrayList<>();
		List<String> duplicates = new ArrayList<>();
		for (Document document : existing) {
			Key key = SchemaDocDigest.keyOf(document);
			if (key == null || !seen.add(key)) {
				duplicates.add(document.getId());
				continue;
			}
			rows.add(row(datasourceId, key, document.getId(), SchemaDocDigest.textHash(document, storesTableText),
					SchemaDocDigest.metaHash(document.getMetadata()), model, now));
		}
		for (int from = 0; from < duplicates.size(); from += SNAPSHOT_BATCH) {
			vectorStoreService
				.deleteDocumentsByIds(duplicates.subList(from, Math.min(duplicates.size(), from + SNAPSHOT_BATCH)));
		}
		transactionTemplate.executeWithoutResult(status -> insertRows(rows));
		log.info("Built schema snapshot of datasource {} from {} existing documents ({} duplicates removed)",
				datasourceId, existing.size(), duplicates.size());
		// 重新读出，拿到数据库生成的 id
		return snapshotMapper.selectByDatasource(datasourceId);
	}

	private void applyBatch(Integer datasourceId, DbConfigBO config, String model, List<String> tableNames,
			Map<String, List<Change>> changesByTable, Map<String, TableInfoBO> tableByName,
			SchemaInitProgress progress) {
		List<Document> toWrite = new ArrayList<>();
		List<String> replacedIds = new ArrayList<>();
		Map<String, Map<String, Object>> metadataChanges = new LinkedHashMap<>();
		List<Long> staleRowIds = new ArrayList<>();
		List<SchemaDocSnapshot> newRows = new ArrayList<>();
		LocalDateTime now = LocalDateTime.now();
		int count = 0;
		for (String tableName : tableNames) {
			List<Change> changes = changesByTable.get(tableName);
			// 有列要生成向量的表查一次样本值（R4）
			if (changes.stream().anyMatch(c -> c.kind() != Kind.META && c.doc().key().isColumn())) {
				tableMetadataService.fillSamples(config, tableByName.get(tableName));
			}
			for (Change change : changes) {
				Expected doc = change.doc();
				count++;
				if (change.oldRow() != null) {
					staleRowIds.add(change.oldRow().getId());
				}
				if (change.kind() == Kind.META) {
					metadataChanges.put(change.oldRow().getDocId(),
							SchemaDocDigest.structuralMetadata(doc.document().getMetadata()));
					newRows.add(row(datasourceId, doc.key(), change.oldRow().getDocId(), doc.textHash(), doc.metaHash(),
							model, now));
					continue;
				}
				Map<String, Object> metadata = new HashMap<>(doc.document().getMetadata());
				if (doc.column() != null && doc.column().getSamples() != null) {
					metadata.put("samples", doc.column().getSamples());
				}
				String id = SchemaDocDigest.documentId(datasourceId, doc.key(), doc.textHash());
				toWrite.add(Document.builder().id(id).text(doc.document().getText()).metadata(metadata).build());
				if (change.oldRow() != null && !id.equals(change.oldRow().getDocId())) {
					replacedIds.add(change.oldRow().getDocId());
				}
				newRows.add(row(datasourceId, doc.key(), id, doc.textHash(), doc.metaHash(), model, now));
			}
		}
		// 先写新文档，再删旧文档：中途失败时旧文档仍在，快照没变，重试会写到同样的 ID
		vectorStoreService.addDocuments(datasourceId.toString(), toWrite, written -> {
		});
		vectorStoreService.deleteDocumentsByIds(replacedIds);
		vectorStoreService.mergeMetadataById(metadataChanges);
		transactionTemplate.executeWithoutResult(status -> {
			for (int from = 0; from < staleRowIds.size(); from += SNAPSHOT_BATCH) {
				snapshotMapper
					.deleteByIds(staleRowIds.subList(from, Math.min(staleRowIds.size(), from + SNAPSHOT_BATCH)));
			}
			insertRows(newRows);
		});
		progress.docsWritten(count);
	}

	private void insertRows(List<SchemaDocSnapshot> rows) {
		for (int from = 0; from < rows.size(); from += SNAPSHOT_BATCH) {
			snapshotMapper.insertBatch(rows.subList(from, Math.min(rows.size(), from + SNAPSHOT_BATCH)));
		}
	}

	private static SchemaDocSnapshot row(Integer datasourceId, Key key, String docId, String textHash, String metaHash,
			String model, LocalDateTime now) {
		return SchemaDocSnapshot.builder()
			.datasourceId(datasourceId)
			.docType(key.docType())
			.tableName(key.tableName())
			.columnName(key.columnName())
			.docId(docId)
			.textHash(textHash)
			.metaHash(metaHash)
			.embeddingModel(model)
			.updateTime(now)
			.build();
	}

	private enum Kind {

		/** 新增：生成向量 */
		ADD,
		/** 文本变了：重新生成向量 */
		REEMBED,
		/** 只有 metadata 变了 */
		META

	}

	/** 按当前结构生成的一个文档 */
	private record Expected(Key key, Document document, ColumnInfoBO column, String textHash, String metaHash) {
	}

	private record Change(Kind kind, Expected doc, SchemaDocSnapshot oldRow) {
	}

}
