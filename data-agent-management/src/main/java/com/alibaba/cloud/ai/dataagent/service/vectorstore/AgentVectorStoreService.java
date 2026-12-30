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

import com.alibaba.cloud.ai.dataagent.dto.search.AgentSearchRequest;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.filter.Filter;

import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

public interface AgentVectorStoreService {

	/**
	 * 查询某个Agent的文档 总入口
	 */
	List<Document> search(AgentSearchRequest searchRequest);

	Boolean deleteDocumentsByVectorType(String agentId, String vectorType) throws Exception;

	Boolean deleteDocumentsByMetadata(String agentId, Map<String, Object> metadata);

	/**
	 * @deprecated use {@link #deleteDocumentsByMetadata(String, Map)}.
	 */
	@Deprecated
	default Boolean deleteDocumentsByMetedata(String agentId, Map<String, Object> metadata) {
		return deleteDocumentsByMetadata(agentId, metadata);
	}

	Boolean deleteDocumentsByMetadata(Map<String, Object> metadata);

	/**
	 * Get documents for specified agent
	 */
	List<Document> getDocumentsForAgent(String agentId, String query, String vectorType);

	List<Document> getDocumentsForAgent(String agentId, String query, String vectorType, int topK, double threshold);

	/** 带数据源的检索：业务知识必须传 datasourceId，智能体知识忽略该参数。 */
	List<Document> getDocumentsForAgent(String agentId, String query, String vectorType, Integer datasourceId);

	List<Document> getDocumentsForAgent(String agentId, String query, String vectorType, Integer datasourceId, int topK,
			double threshold);

	/**
	 * Execute a semantic search with an already-built metadata filter.
	 */
	List<Document> similaritySearch(String query, Filter.Expression filterExpression, int topK, double threshold);

	// 通过元数据过滤精确查找
	List<Document> getDocumentsOnlyByFilter(Filter.Expression filterExpression, Integer topK);

	/**
	 * @deprecated use {@link #hasTableDocuments(Integer, List)}.
	 */
	@Deprecated
	boolean hasSchemaDocuments(String datasourceId);

	/**
	 * Check whether all selected tables have schema vectors for the datasource.
	 */
	boolean hasTableDocuments(Integer datasourceId, List<String> tableNames);

	/**
	 * Replace all documents selected by metadata without deleting the currently usable
	 * documents before the new vectors have been written successfully.
	 */
	default void replaceDocumentsByMetadata(Map<String, Object> metadata, List<Document> documents) {
		replaceDocumentsByMetadata(metadata, documents, count -> {
		});
	}

	/**
	 * 同 {@link #replaceDocumentsByMetadata(Map, List)}，每写完一批新文档调用一次
	 * {@code onWritten}，参数是这一批的文档数。
	 * @return 实际写入的文档（ID 和旧文档冲突时会换成新的 ID）
	 */
	List<Document> replaceDocumentsByMetadata(Map<String, Object> metadata, List<Document> documents,
			IntConsumer onWritten);

	/** 按条件查出全部文档（分页读取，不受单次查询条数限制），不返回向量。 */
	List<Document> getAllDocumentsByFilter(Filter.Expression filterExpression);

	/**
	 * 写入文档（校验 metadata 归属），每写完一批调用一次 {@code onWritten}。文档 ID 已存在时覆盖。
	 */
	void addDocuments(String ownerId, List<Document> documents, IntConsumer onWritten);

	/** 按文档 ID 删除。 */
	void deleteDocumentsByIds(List<String> ids);

	/**
	 * 按文档 ID 合并 metadata（只覆盖给定的键，不改文本和向量）。要求 {@link #supportsMetadataUpdate()}。
	 * @return 更新的文档数
	 */
	int mergeMetadataById(Map<String, Map<String, Object>> changesById);

	/**
	 * 表文档是否存储文本（并生成向量）。agentic 模式下 Elasticsearch 只存表的 metadata，文本为空。
	 */
	boolean storesTableText();

	void addDocuments(String agentId, List<Document> documents);

	/** 向量库是否支持只改 metadata（决定召回开关是写在文档上，还是每次查 MySQL）。 */
	boolean supportsMetadataUpdate();

	/**
	 * 按 metadata 匹配条件（各键相等）批量更新 metadata，只覆盖 {@code changes} 里的键。
	 * @return 更新的文档数
	 */
	int updateMetadata(Map<String, Object> match, Map<String, Object> changes);

	/**
	 * 把一批知识对应文档的召回开关设为 {@code recall}；已经是这个值的文档不会被改写。
	 * <p>
	 * 按 id 分批（每批 {@value AgentVectorStoreServiceImpl#RECALL_SYNC_BATCH_SIZE}
	 * 个）发请求，用于启动时的批量同步。
	 * @param agentId 智能体 id
	 * @param vectorType 文档类型（业务知识或智能体知识）
	 * @param idKey metadata 中知识 id 的字段名
	 * @param ids 知识 id，类型要与写入 metadata 时一致
	 * @param recall 目标值
	 * @return 实际改写的文档数
	 */
	int updateRecallFlags(String agentId, String vectorType, String idKey, List<?> ids, boolean recall);

	/**
	 * 按 id 批量合并知识文档的 metadata（只改给定键，不重算向量）；值与现有 metadata 都一致的文档跳过。
	 */
	int updateKnowledgeMetadata(String agentId, String vectorType, String idKey, List<?> ids,
			Map<String, Object> changes);

}
