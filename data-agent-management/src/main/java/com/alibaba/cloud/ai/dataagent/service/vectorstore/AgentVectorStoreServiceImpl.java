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
package com.alibaba.cloud.ai.dataagent.service.vectorstore;

import com.alibaba.cloud.ai.dataagent.constant.Constant;
import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.dto.search.AgentSearchRequest;
import com.alibaba.cloud.ai.dataagent.dto.search.HybridSearchRequest;
import com.alibaba.cloud.ai.dataagent.service.hybrid.retrieval.HybridRetrievalStrategy;
import com.alibaba.cloud.ai.dataagent.service.vector.MetadataDocumentRetriever;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.ai.vectorstore.filter.FilterExpressionTextParser;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;

import java.util.*;
import java.util.function.IntConsumer;

import static com.alibaba.cloud.ai.dataagent.service.vectorstore.DynamicFilterService.buildFilterExpressionString;

@Slf4j
@Service
public class AgentVectorStoreServiceImpl implements AgentVectorStoreService {

	private final VectorStore vectorStore;

	private final Optional<HybridRetrievalStrategy> hybridRetrievalStrategy;

	private final DataAgentProperties dataAgentProperties;

	private final DynamicFilterService dynamicFilterService;

	private final MetadataDocumentRetriever metadataDocumentRetriever;

	@Autowired
	public AgentVectorStoreServiceImpl(VectorStore vectorStore,
			Optional<HybridRetrievalStrategy> hybridRetrievalStrategy, DataAgentProperties dataAgentProperties,
			DynamicFilterService dynamicFilterService, MetadataDocumentRetriever metadataDocumentRetriever) {
		this.vectorStore = vectorStore;
		this.hybridRetrievalStrategy = hybridRetrievalStrategy;
		this.dataAgentProperties = dataAgentProperties;
		this.dynamicFilterService = dynamicFilterService;
		this.metadataDocumentRetriever = metadataDocumentRetriever;
		log.info("VectorStore type: {}", vectorStore.getClass().getSimpleName());
	}

	AgentVectorStoreServiceImpl(VectorStore vectorStore, Optional<HybridRetrievalStrategy> hybridRetrievalStrategy,
			DataAgentProperties dataAgentProperties, DynamicFilterService dynamicFilterService) {
		this(vectorStore, hybridRetrievalStrategy, dataAgentProperties, dynamicFilterService,
				new MetadataDocumentRetriever(new StandardEnvironment()));
	}

	@Override
	public List<Document> search(AgentSearchRequest searchRequest) {
		Assert.hasText(searchRequest.getAgentId(), "AgentId cannot be empty");
		Assert.hasText(searchRequest.getDocVectorType(), "DocVectorType cannot be empty");

		Filter.Expression filter = dynamicFilterService.buildDynamicFilter(searchRequest.getAgentId(),
				searchRequest.getDocVectorType(), supportsMetadataUpdate(), searchRequest.getDatasourceId());
		// 根据agentId vectorType找不到要 召回 的业务知识或者智能体知识
		if (filter == null) {
			log.warn(
					"Dynamic filter returned null (no valid ids), returning empty result directly.AgentId: {}, VectorType: {}",
					searchRequest.getAgentId(), searchRequest.getDocVectorType());
			return Collections.emptyList();
		}

		HybridSearchRequest hybridRequest = HybridSearchRequest.builder()
			.query(searchRequest.getQuery())
			.topK(searchRequest.getTopK())
			.similarityThreshold(searchRequest.getSimilarityThreshold())
			.filterExpression(filter)
			.build();

		if (dataAgentProperties.getVectorStore().isEnableHybridSearch() && hybridRetrievalStrategy.isPresent()) {
			return hybridRetrievalStrategy.get().retrieve(hybridRequest);
		}
		log.debug("Hybrid search is not enabled. use vector-search only");
		List<Document> results = vectorStore.similaritySearch(hybridRequest.toVectorSearchRequest());
		log.debug("Search completed with vectorType: {}, found {} documents for SearchRequest: {}",
				searchRequest.getDocVectorType(), results.size(), searchRequest);
		return results;

	}

	@Override
	public Boolean deleteDocumentsByVectorType(String agentId, String vectorType) throws Exception {
		Assert.notNull(agentId, "AgentId cannot be null.");
		Assert.notNull(vectorType, "VectorType cannot be null.");

		Map<String, Object> metadata = new HashMap<>(Map.ofEntries(Map.entry(Constant.AGENT_ID, agentId),
				Map.entry(DocumentMetadataConstant.VECTOR_TYPE, vectorType)));

		return this.deleteDocumentsByMetadata(agentId, metadata);
	}

	@Override
	public void addDocuments(String agentId, List<Document> documents) {
		Assert.notNull(agentId, "AgentId cannot be null.");
		Assert.notEmpty(documents, "Documents cannot be empty.");
		validateDocumentMetadata(agentId, documents);
		addInBatches(documents);
	}

	@Override
	public void addDocuments(String ownerId, List<Document> documents, IntConsumer onWritten) {
		Assert.notNull(ownerId, "Owner id cannot be null.");
		if (documents.isEmpty()) {
			return;
		}
		validateDocumentMetadata(ownerId, documents);
		addInBatches(documents, onWritten);
	}

	@Override
	public List<Document> getAllDocumentsByFilter(Filter.Expression filterExpression) {
		Assert.notNull(filterExpression, "Filter expression cannot be null.");
		return metadataDocumentRetriever.findAll(vectorStore, filterExpression);
	}

	@Override
	public void deleteDocumentsByIds(List<String> ids) {
		if (ids != null && !ids.isEmpty()) {
			vectorStore.delete(ids);
		}
	}

	@Override
	public int mergeMetadataById(Map<String, Map<String, Object>> changesById) {
		if (changesById == null || changesById.isEmpty()) {
			return 0;
		}
		return metadataDocumentRetriever.mergeMetadataById(vectorStore, changesById);
	}

	@Override
	public boolean storesTableText() {
		return !(vectorStore instanceof StableElasticsearchVectorStore stable && stable.isMetadataOnlyTables());
	}

	/**
	 * 分批写入向量库。Spring AI 的 ES 实现把一次 add 的全部文档放进一个 bulk 请求，每个文档带完整向量（1024 维约 10 KB）， large
	 * 档 2.4 万个 schema 文档一次写入会超过 ES 默认的 100 MB 请求上限（413）。
	 */
	private void addInBatches(List<Document> documents) {
		addInBatches(documents, count -> {
		});
	}

	private void addInBatches(List<Document> documents, IntConsumer onWritten) {
		int batchSize = Math.max(1, dataAgentProperties.getVectorStore().getWriteBatchSize());
		for (int i = 0; i < documents.size(); i += batchSize) {
			List<Document> batch = documents.subList(i, Math.min(documents.size(), i + batchSize));
			vectorStore.add(batch);
			onWritten.accept(batch.size());
		}
	}

	private void validateDocumentMetadata(String ownerId, List<Document> documents) {
		// 验证文档中 metadata 的一致性
		for (Document document : documents) {
			Assert.notNull(document.getMetadata(), "Document metadata cannot be null.");

			String vectorType = (String) document.getMetadata().get(DocumentMetadataConstant.VECTOR_TYPE);

			// 根据 vectorType 验证不同的字段
			if (DocumentMetadataConstant.TABLE.equals(vectorType)
					|| DocumentMetadataConstant.COLUMN.equals(vectorType)) {
				// 表和列必须包含 datasourceId
				Assert.isTrue(document.getMetadata().containsKey(Constant.DATASOURCE_ID),
						"Document metadata must contain datasourceId for TABLE/COLUMN type.");
				Assert.isTrue(ownerId.equals(document.getMetadata().get(Constant.DATASOURCE_ID).toString()),
						"Document metadata datasourceId does not match.");
			}
			else {
				// 知识库和业务术语必须包含 agentId
				Assert.isTrue(document.getMetadata().containsKey(Constant.AGENT_ID),
						"Document metadata must contain agentId.");
				Assert.isTrue(document.getMetadata().get(Constant.AGENT_ID).equals(ownerId),
						"Document metadata agentId does not match.");
			}
		}
	}

	@Override
	public boolean supportsMetadataUpdate() {
		return metadataDocumentRetriever.supportsMetadataUpdate(vectorStore);
	}

	@Override
	public int updateMetadata(Map<String, Object> match, Map<String, Object> changes) {
		Assert.notEmpty(match, "Match conditions cannot be empty.");
		Assert.notEmpty(changes, "Changes cannot be empty.");
		Filter.Expression filter = new FilterExpressionTextParser().parse(buildFilterExpressionString(match));
		int updated = metadataDocumentRetriever.updateMetadata(vectorStore, filter, changes);
		log.info("Updated metadata {} on {} documents matching {}", changes, updated, match);
		return updated;
	}

	/** updateRecallFlags 每批的 id 数：ES 把条件展开成 query_string 子句，过多会报 too many clauses。 */
	static final int RECALL_SYNC_BATCH_SIZE = 100;

	@Override
	public int updateRecallFlags(String agentId, String vectorType, String idKey, List<?> ids, boolean recall) {
		return updateKnowledgeMetadata(agentId, vectorType, idKey, ids,
				Map.of(DocumentMetadataConstant.RECALL, recall));
	}

	@Override
	public int updateKnowledgeMetadata(String agentId, String vectorType, String idKey, List<?> ids,
			Map<String, Object> changes) {
		Assert.hasText(agentId, "AgentId cannot be empty.");
		Assert.hasText(vectorType, "VectorType cannot be empty.");
		Assert.hasText(idKey, "IdKey cannot be empty.");
		Assert.notEmpty(changes, "Changes cannot be empty.");
		if (ids == null || ids.isEmpty()) {
			return 0;
		}
		FilterExpressionBuilder b = new FilterExpressionBuilder();
		int updated = 0;
		for (int from = 0; from < ids.size(); from += RECALL_SYNC_BATCH_SIZE) {
			List<?> batch = ids.subList(from, Math.min(from + RECALL_SYNC_BATCH_SIZE, ids.size()));
			// 用 OR 连接 EQ 而不是 IN：SimpleVectorStore 把 IN 转成 SpEL 整数列表，和 Long 型 id 比较不相等
			FilterExpressionBuilder.Op anyId = b.eq(idKey, batch.get(0));
			for (int i = 1; i < batch.size(); i++) {
				anyId = b.or(anyId, b.eq(idKey, batch.get(i)));
			}
			// 只改值不同的文档（包括还没有该字段的旧文档），已一致的不重写
			FilterExpressionBuilder.Op pending = null;
			for (Map.Entry<String, Object> change : changes.entrySet()) {
				FilterExpressionBuilder.Op mismatch = b.ne(change.getKey(), change.getValue());
				pending = pending == null ? mismatch : b.or(pending, mismatch);
			}
			Filter.Expression filter = b
				.and(b.and(b.eq(Constant.AGENT_ID, agentId), b.eq(DocumentMetadataConstant.VECTOR_TYPE, vectorType)),
						b.and(b.group(anyId), b.group(pending)))
				.build();
			updated += metadataDocumentRetriever.updateMetadata(vectorStore, filter, changes);
		}
		log.info("Metadata {} synced for {} {} items of agent {}: {} documents updated", changes, ids.size(), vectorType,
				agentId, updated);
		return updated;
	}

	@Override
	public Boolean deleteDocumentsByMetadata(Map<String, Object> metadata) {
		Assert.notNull(metadata, "Metadata cannot be null.");
		String filterExpression = buildFilterExpressionString(metadata);

		if (vectorStore instanceof MetadataAwareSimpleVectorStore simpleVectorStore) {
			int deleted = simpleVectorStore.deleteByMetadata(metadata);
			log.info("Deleted {} documents by metadata from SimpleVectorStore", deleted);
		}
		else if (vectorStore instanceof SimpleVectorStore) {
			batchDelDocumentsWithFilter(filterExpression);
		}
		else {
			try {
				vectorStore.delete(filterExpression);
			}
			catch (Exception e) {
				// Collection 不存在时（首次初始化），delete 会报错，这是正常的，忽略即可
				String msg = e.getMessage();
				if (msg != null && msg.contains("collection not found")) {
					log.info("Collection not found, skip delete (first initialization): {}", filterExpression);
				}
				else {
					throw e;
				}
			}
		}

		return true;
	}

	@Override
	public Boolean deleteDocumentsByMetadata(String agentId, Map<String, Object> metadata) {
		Assert.hasText(agentId, "AgentId cannot be empty.");
		Assert.notNull(metadata, "Metadata cannot be null.");
		// 在内部副本中补充 agentId，兼容 Map.of 等不可变入参，也避免修改调用方状态
		Map<String, Object> scopedMetadata = new HashMap<>(metadata);
		scopedMetadata.put(Constant.AGENT_ID, agentId);
		String filterExpression = buildFilterExpressionString(scopedMetadata);

		if (vectorStore instanceof MetadataAwareSimpleVectorStore simpleVectorStore) {
			int deleted = simpleVectorStore.deleteByMetadata(scopedMetadata);
			log.info("Deleted {} documents for agent {} from SimpleVectorStore", deleted, agentId);
		}
		else if (vectorStore instanceof SimpleVectorStore) {
			// Keep compatibility with user-supplied SimpleVectorStore beans.
			batchDelDocumentsWithFilter(filterExpression);
		}
		else {
			try {
				vectorStore.delete(filterExpression);
			}
			catch (Exception e) {
				String msg = e.getMessage();
				if (msg != null && msg.contains("collection not found")) {
					log.info("Collection not found, skip delete (first initialization): {}", filterExpression);
				}
				else {
					throw e;
				}
			}
		}

		return true;
	}

	private void batchDelDocumentsWithFilter(String filterExpression) {
		Set<String> seenDocumentIds = new HashSet<>();
		// 分批获取，因为Milvus等向量数据库的topK有限制
		List<Document> batch;
		int newDocumentsCount;
		int totalDeleted = 0;

		do {
			batch = metadataDocumentRetriever.find(vectorStore,
					new FilterExpressionTextParser().parse(filterExpression),
					dataAgentProperties.getVectorStore().getBatchDelTopkLimit());

			// 过滤掉已经处理过的文档，只删除未处理的文档
			List<String> idsToDelete = new ArrayList<>();
			newDocumentsCount = 0;

			for (Document doc : batch) {
				if (seenDocumentIds.add(doc.getId())) {
					// 如果add返回true，表示这是一个新的文档ID
					idsToDelete.add(doc.getId());
					newDocumentsCount++;
				}
			}

			// 删除这批新文档
			if (!idsToDelete.isEmpty()) {
				vectorStore.delete(idsToDelete);
				totalDeleted += idsToDelete.size();
			}

		}
		while (newDocumentsCount > 0); // 只有当获取到新文档时才继续循环

		log.info("Deleted {} documents with filter expression: {}", totalDeleted, filterExpression);
	}

	@Override
	public List<Document> getDocumentsForAgent(String agentId, String query, String vectorType) {
		return getDocumentsForAgent(agentId, query, vectorType, null);
	}

	@Override
	public List<Document> getDocumentsForAgent(String agentId, String query, String vectorType, int topK,
			double threshold) {
		return getDocumentsForAgent(agentId, query, vectorType, null, topK, threshold);
	}

	@Override
	public List<Document> getDocumentsForAgent(String agentId, String query, String vectorType, Integer datasourceId) {
		// 使用全局默认配置
		int defaultTopK = dataAgentProperties.getVectorStore().getDefaultTopkLimit();
		double defaultThreshold = dataAgentProperties.getVectorStore().getDefaultSimilarityThreshold();
		return getDocumentsForAgent(agentId, query, vectorType, datasourceId, defaultTopK, defaultThreshold);
	}

	@Override
	public List<Document> getDocumentsForAgent(String agentId, String query, String vectorType, Integer datasourceId,
			int topK, double threshold) {
		AgentSearchRequest searchRequest = AgentSearchRequest.builder()
			.agentId(agentId)
			.docVectorType(vectorType)
			.datasourceId(datasourceId)
			.query(query)
			.topK(topK) // 使用传入的参数
			.similarityThreshold(threshold) // 使用传入的参数
			.build();
		return search(searchRequest);
	}

	@Override
	public List<Document> similaritySearch(String query, Filter.Expression filterExpression, int topK,
			double threshold) {
		Assert.hasText(query, "Query cannot be empty.");
		Assert.notNull(filterExpression, "Filter expression cannot be null.");
		Assert.isTrue(topK > 0, "TopK must be greater than zero.");
		Assert.isTrue(threshold >= 0.0 && threshold <= 1.0, "Similarity threshold must be between 0 and 1.");

		SearchRequest searchRequest = SearchRequest.builder()
			.query(query)
			.topK(topK)
			.filterExpression(filterExpression)
			.similarityThreshold(threshold)
			.build();
		return vectorStore.similaritySearch(searchRequest);
	}

	@Override
	public List<Document> getDocumentsOnlyByFilter(Filter.Expression filterExpression, Integer topK) {
		Assert.notNull(filterExpression, "filterExpression cannot be null.");
		if (topK == null)
			topK = dataAgentProperties.getVectorStore().getDefaultTopkLimit();
		return metadataDocumentRetriever.find(vectorStore, filterExpression, topK);
	}

	@Override
	public boolean hasSchemaDocuments(String datasourceId) {
		Filter.Expression filter = new FilterExpressionTextParser()
			.parse(buildFilterExpressionString(Map.of(Constant.DATASOURCE_ID, datasourceId)));
		return !getDocumentsOnlyByFilter(filter, 1).isEmpty();
	}

	/**
	 * hasTableDocuments 每次查询的表名个数。ES 上 IN 条件会被转成 query_string，只有第一个值限定在 name 字段，其余值查所有字段，
	 * 实测超过约 250 个值就报 too many clauses。
	 */
	static final int TABLE_CHECK_BATCH_SIZE = 100;

	@Override
	public boolean hasTableDocuments(Integer datasourceId, List<String> tableNames) {
		Assert.notNull(datasourceId, "DatasourceId cannot be null.");
		Assert.notEmpty(tableNames, "Table names cannot be empty.");
		// 分批查询：几千张表一次放进 IN 条件，ES 会因子句过多报错（启动时被误判为"未初始化"）
		Set<String> storedTableNames = new HashSet<>();
		for (int from = 0; from < tableNames.size(); from += TABLE_CHECK_BATCH_SIZE) {
			List<String> batch = tableNames.subList(from, Math.min(from + TABLE_CHECK_BATCH_SIZE, tableNames.size()));
			Filter.Expression filter = DynamicFilterService.buildFilterExpressionForSearchTables(datasourceId, batch);
			for (Document document : getDocumentsOnlyByFilter(filter, batch.size() + 5)) {
				Object name = document.getMetadata().get(DocumentMetadataConstant.NAME);
				if (name != null) {
					storedTableNames.add(name.toString());
				}
			}
			if (!storedTableNames.containsAll(batch)) {
				return false;
			}
		}
		return true;
	}

	@Override
	public List<Document> replaceDocumentsByMetadata(Map<String, Object> metadata, List<Document> documents,
			IntConsumer onWritten) {
		Assert.notEmpty(metadata, "Metadata cannot be empty.");
		Assert.notEmpty(documents, "Replacement documents cannot be empty.");
		String filterExpression = buildFilterExpressionString(metadata);
		List<Document> oldDocuments = getDocumentsOnlyByFilter(new FilterExpressionTextParser().parse(filterExpression),
				dataAgentProperties.getVectorStore().getBatchDelTopkLimit());
		if (oldDocuments.size() >= dataAgentProperties.getVectorStore().getBatchDelTopkLimit()) {
			throw new IllegalStateException(
					"Too many existing vector documents to replace safely; increase batch-del-topk-limit");
		}

		Object ownerId = metadata.getOrDefault(Constant.AGENT_ID, metadata.get(Constant.DATASOURCE_ID));
		Assert.notNull(ownerId, "Replacement metadata must contain agentId or datasourceId.");
		validateReplacementMetadata(metadata, documents);
		validateDocumentMetadata(ownerId.toString(), documents);
		Set<String> oldDocumentIdSet = oldDocuments.stream()
			.map(Document::getId)
			.collect(java.util.stream.Collectors.toSet());
		List<Document> replacementDocuments = ensureFreshDocumentIds(documents, oldDocumentIdSet);
		List<String> newDocumentIds = replacementDocuments.stream().map(Document::getId).toList();
		Set<String> newDocumentIdSet = new HashSet<>(newDocumentIds);
		try {
			addInBatches(replacementDocuments, onWritten);
			List<String> oldDocumentIds = oldDocuments.stream()
				.map(Document::getId)
				.filter(id -> !newDocumentIdSet.contains(id))
				.toList();
			if (!oldDocumentIds.isEmpty()) {
				vectorStore.delete(oldDocumentIds);
			}
			return replacementDocuments;
		}
		catch (Exception replacementFailure) {
			try {
				if (!newDocumentIds.isEmpty()) {
					vectorStore.delete(newDocumentIds);
				}
			}
			catch (Exception rollbackFailure) {
				replacementFailure.addSuppressed(rollbackFailure);
			}
			throw replacementFailure;
		}
	}

	private void validateReplacementMetadata(Map<String, Object> identityMetadata, List<Document> documents) {
		for (Document document : documents) {
			for (Map.Entry<String, Object> identity : identityMetadata.entrySet()) {
				Assert.isTrue(Objects.equals(identity.getValue(), document.getMetadata().get(identity.getKey())),
						"Replacement document metadata does not match identity key: " + identity.getKey());
			}
		}
	}

	private List<Document> ensureFreshDocumentIds(List<Document> documents, Set<String> oldDocumentIds) {
		Set<String> assignedIds = new HashSet<>();
		return documents.stream().map(document -> {
			String id = document.getId();
			if (oldDocumentIds.contains(id) || !assignedIds.add(id)) {
				String freshId;
				do {
					freshId = UUID.randomUUID().toString();
				}
				while (oldDocumentIds.contains(freshId) || !assignedIds.add(freshId));
				return document.mutate().id(freshId).build();
			}
			return document;
		}).toList();
	}

}
