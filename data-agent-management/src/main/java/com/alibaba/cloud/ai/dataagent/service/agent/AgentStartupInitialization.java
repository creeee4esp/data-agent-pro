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
package com.alibaba.cloud.ai.dataagent.service.agent;

import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.entity.Agent;
import com.alibaba.cloud.ai.dataagent.entity.AgentDatasource;
import com.alibaba.cloud.ai.dataagent.enums.EmbeddingStatus;
import com.alibaba.cloud.ai.dataagent.enums.ModelType;
import com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus;
import com.alibaba.cloud.ai.dataagent.mapper.AgentKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.mapper.BusinessKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.aimodelconfig.ModelConfigDataService;
import com.alibaba.cloud.ai.dataagent.service.business.BusinessKnowledgeService;
import com.alibaba.cloud.ai.dataagent.service.datasource.AgentDatasourceService;
import com.alibaba.cloud.ai.dataagent.service.knowledge.AgentKnowledgeService;
import com.alibaba.cloud.ai.dataagent.service.knowledge.KnowledgeEmbeddingQueue;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaInitJobService;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor
public class AgentStartupInitialization implements ApplicationRunner, DisposableBean {

	private final AgentService agentService;

	private final AgentVectorStoreService agentVectorStoreService;

	private final AgentDatasourceService agentDatasourceService;

	private final BusinessKnowledgeService businessKnowledgeService;

	private final AgentKnowledgeService agentKnowledgeService;

	private final BusinessKnowledgeMapper businessKnowledgeMapper;

	private final AgentKnowledgeMapper agentKnowledgeMapper;

	private final ModelConfigDataService modelConfigDataService;

	private final ExecutorService executorService;

	private final KnowledgeEmbeddingQueue embeddingQueue;

	private final SchemaInitJobService schemaInitJobService;

	private final DataAgentProperties properties;

	@Override
	public void run(ApplicationArguments args) {
		log.info("Starting automatic initialization of published agents...");

		try {
			// 因为异步可以让初始化过程在后台运行，不会阻塞Spring启动主线程，提高启动速度和响应性；即使初始化很耗时也不会影响主程序正常启动。
			CompletableFuture.runAsync(() -> {
				initializePublishedAgents();
				syncRecallFlags();
				// 刚启动时本进程还没有任何排队中的任务，所有 PENDING 都是丢失的事件，不加时间条件
				recoverEmbeddings(LocalDateTime.now());
			}, executorService).exceptionally(throwable -> {
				log.error("Error during agent initialization: {}", throwable.getMessage());
				return null;
			});

		}
		catch (Exception e) {
			log.error("Failed to start agent initialization process", e);
		}
	}

	/**
	 * 按 MySQL 把每条知识的召回开关写到向量库 metadata（recall=true/false）。
	 * <p>
	 * 用于兼容加 recall 字段之前写入的文档：检索按 {@code recall == true} 过滤，没有这个字段的旧文档在同步完成前检索不到。
	 * 操作是幂等的，每次启动执行一次；开关变更时已实时同步。
	 */
	void syncRecallFlags() {
		if (!agentVectorStoreService.supportsMetadataUpdate()) {
			return;
		}
		try {
			// 按（智能体, 数据源, 目标值）分组后批量更新，把 recall 和 datasourceId 一起写回；未绑定行跳过
			Map<BusinessSyncGroup, List<Object>> businessGroups = new TreeMap<>();
			for (var knowledge : businessKnowledgeMapper.selectAll()) {
				if (knowledge.getIsDeleted() != null && knowledge.getIsDeleted() == 1
						|| knowledge.getDatasourceId() == null) {
					continue;
				}
				BusinessSyncGroup key = new BusinessSyncGroup(knowledge.getAgentId().toString(),
						knowledge.getDatasourceId().toString(), isRecalled(knowledge.getIsRecall()));
				businessGroups.computeIfAbsent(key, k -> new ArrayList<>()).add(knowledge.getId());
			}
			int updated = 0;
			for (Map.Entry<BusinessSyncGroup, List<Object>> group : businessGroups.entrySet()) {
				BusinessSyncGroup key = group.getKey();
				updated += agentVectorStoreService.updateKnowledgeMetadata(key.agentId(),
						DocumentMetadataConstant.BUSINESS_TERM, DocumentMetadataConstant.DB_BUSINESS_TERM_ID,
						group.getValue(), Map.of(DocumentMetadataConstant.RECALL, key.recall(),
								com.alibaba.cloud.ai.dataagent.constant.Constant.DATASOURCE_ID, key.datasourceId()));
			}
			Map<String, Map<Boolean, List<Object>>> agentKnowledgeGroups = new TreeMap<>();
			for (var knowledge : agentKnowledgeMapper.selectForRecallSync()) {
				group(agentKnowledgeGroups, knowledge.getAgentId().toString(), isRecalled(knowledge.getIsRecall()),
						knowledge.getId());
			}
			updated += syncGroups(agentKnowledgeGroups, DocumentMetadataConstant.AGENT_KNOWLEDGE,
					DocumentMetadataConstant.DB_AGENT_KNOWLEDGE_ID);
			log.info("Recall flags synced to vector store: {} documents updated", updated);
		}
		catch (RuntimeException e) {
			log.warn("Failed to sync recall flags to vector store: {}", e.getMessage());
		}
	}

	private record BusinessSyncGroup(String agentId, String datasourceId, boolean recall)
			implements Comparable<BusinessSyncGroup> {

		@Override
		public int compareTo(BusinessSyncGroup other) {
			int c = agentId.compareTo(other.agentId);
			if (c != 0) {
				return c;
			}
			c = datasourceId.compareTo(other.datasourceId);
			return c != 0 ? c : Boolean.compare(recall, other.recall);
		}
	}

	private static void group(Map<String, Map<Boolean, List<Object>>> groups, String agentId, boolean recall,
			Object id) {
		groups.computeIfAbsent(agentId, k -> new TreeMap<>()).computeIfAbsent(recall, k -> new ArrayList<>()).add(id);
	}

	private int syncGroups(Map<String, Map<Boolean, List<Object>>> groups, String vectorType, String idKey) {
		int updated = 0;
		for (Map.Entry<String, Map<Boolean, List<Object>>> agent : groups.entrySet()) {
			for (Map.Entry<Boolean, List<Object>> byValue : agent.getValue().entrySet()) {
				updated += agentVectorStoreService.updateRecallFlags(agent.getKey(), vectorType, idKey,
						byValue.getValue(), byValue.getKey());
			}
		}
		return updated;
	}

	/** is_recall 为 null 时按召回处理（与数据库默认值 1 一致）。 */
	private static boolean isRecalled(Integer isRecall) {
		return isRecall == null || isRecall == 1;
	}

	/**
	 * Recover events lost after transaction commit and jobs left in PROCESSING by a
	 * process crash. The age guard prevents competing with healthy in-flight work.
	 * <p>
	 * PENDING 也要加时间条件，并跳过本进程里已在排队的知识：大批量导入时几百条正常排队的 PENDING 会被每 5 分钟重新提交一遍，造成重复向量化。
	 */
	@Scheduled(initialDelayString = "${spring.ai.alibaba.data-agent.embedding-recovery.initial-delay-ms:300000}",
			fixedDelayString = "${spring.ai.alibaba.data-agent.embedding-recovery.fixed-delay-ms:300000}")
	public void recoverPendingEmbeddings() {
		recoverEmbeddings(LocalDateTime.now().minus(properties.getKnowledgeEmbedding().getPendingRecoveryAge()));
	}

	void recoverEmbeddings(LocalDateTime pendingBefore) {
		if (!hasActiveEmbeddingModel()) {
			log.warn("No active EMBEDDING model configured; pending knowledge will remain pending");
			return;
		}
		LocalDateTime staleBefore = LocalDateTime.now().minusMinutes(10);
		int recoveredBusinessJobs = businessKnowledgeMapper.resetStaleProcessing(staleBefore);
		int recoveredAgentJobs = agentKnowledgeMapper.resetStaleProcessing(staleBefore);
		if (recoveredBusinessJobs + recoveredAgentJobs > 0) {
			log.warn("Recovered {} stale business and {} stale agent embedding jobs", recoveredBusinessJobs,
					recoveredAgentJobs);
		}
		embedPendingBusinessKnowledge(pendingBefore);
		embedPendingAgentKnowledge(pendingBefore);
	}

	private boolean hasActiveEmbeddingModel() {
		try {
			return modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING) != null;
		}
		catch (Exception e) {
			log.warn("Unable to inspect active EMBEDDING model; skipping startup embedding: {}", e.getMessage());
			return false;
		}
	}

	/** Initialize all published agents */
	private void initializePublishedAgents() {
		try {
			List<Agent> publishedAgents = agentService.findByStatus("published");

			if (publishedAgents.isEmpty()) {
				log.info("No published agents found, skipping initialization");
				return;
			}

			log.info("Found {} published agents, starting initialization...", publishedAgents.size());

			int successCount = 0;
			int failureCount = 0;

			for (Agent agent : publishedAgents) {
				try {
					boolean initialized = initializeAgentDataSource(agent);
					if (initialized) {
						successCount++;
						log.info("Schema vectors ready or init job submitted for agent: {} (ID: {})", agent.getName(),
								agent.getId());
					}
					else {
						failureCount++;
						log.warn("Failed to initialize agent: {} (ID: {}) - no active datasource or tables",
								agent.getName(), agent.getId());
					}
				}
				catch (Exception e) {
					failureCount++;
					log.error("Error initializing agent: {} (ID: {}, reason: {})", agent.getName(), agent.getId(),
							e.getMessage());
				}

			}

			log.info("Agent initialization completed. Success: {}, Failed: {}, Total: {}", successCount, failureCount,
					publishedAgents.size());

		}
		catch (Exception e) {
			log.error("Error during published agents initialization", e);
		}
	}

	/**
	 * Initialize the data source for a single agent
	 * @param agent The agent
	 * @return Whether the initialization was successful
	 */
	private boolean initializeAgentDataSource(Agent agent) {
		try {
			Long agentId = agent.getId();

			AgentDatasource activeDatasource = agentDatasourceService.getCurrentAgentDatasource(agentId);
			if (activeDatasource == null) {
				log.warn("Agent {} has no active datasource", agentId);
				return false;
			}

			Integer datasourceId = activeDatasource.getDatasourceId();
			List<String> tables = activeDatasource.getSelectTables();

			if (tables.isEmpty()) {
				log.warn("Datasource {} has no tables available for agent {}", datasourceId, agentId);
				return false;
			}

			if (isAlreadyInitialized(datasourceId, tables)) {
				log.info("Datasource {} already has all selected schema vectors, skipping initialization",
						datasourceId);
				return true;
			}

			log.info("Submitting schema init job for agent {} with datasource {} and {} tables", agentId, datasourceId,
					tables.size());
			SchemaInitJobService.Submission submission = schemaInitJobService.submit(agentId, datasourceId, tables,
					SchemaInitJobStatus.Trigger.STARTUP, SchemaInitJobStatus.Mode.INCREMENTAL);
			log.info("Schema init job {} for datasource {} ({})", submission.job().getId(), datasourceId,
					submission.created() ? "submitted" : "already active");
			return true;

		}
		catch (Exception e) {
			log.error("Error initializing datasource for agent {}, reason: {}", agent.getId(), e.getMessage());
			return false;
		}
	}

	private boolean isAlreadyInitialized(Integer datasourceId, List<String> tableNames) {
		try {
			return agentVectorStoreService.hasTableDocuments(datasourceId, tableNames);
		}
		catch (Exception e) {
			log.error("Failed to check schema vector initialization for datasource: {}, assuming not initialized",
					datasourceId, e);
			return false;
		}
	}

	/**
	 * Auto-embed PENDING business knowledge records on startup.
	 * <p>
	 * Seed data inserted via data.sql has embedding_status='PENDING' but was never
	 * embedded because it bypassed the addKnowledge API. This method finds all such
	 * records (is_recall=1, is_deleted=0, embedding_status=PENDING) and triggers
	 * embedding for each one.
	 */
	private void embedPendingBusinessKnowledge(LocalDateTime pendingBefore) {
		try {
			var allKnowledge = businessKnowledgeMapper.selectAll();
			var pendingKnowledge = allKnowledge.stream()
				.filter(k -> k.getEmbeddingStatus() == EmbeddingStatus.PENDING)
				.filter(k -> k.getIsRecall() != null && k.getIsRecall() == 1)
				.filter(k -> k.getUpdatedTime() == null || k.getUpdatedTime().isBefore(pendingBefore))
				.toList();

			if (pendingKnowledge.isEmpty()) {
				log.info("No pending business knowledge to embed");
				return;
			}

			log.info("Found {} pending business knowledge records, starting auto-embedding...",
					pendingKnowledge.size());

			int successCount = 0;
			int failureCount = 0;
			for (var knowledge : pendingKnowledge) {
				try {
					businessKnowledgeService.retryEmbedding(knowledge.getId());
					successCount++;
				}
				catch (Exception e) {
					failureCount++;
					log.error("Failed to auto-embed business knowledge id={}: {}", knowledge.getId(), e.getMessage());
				}
			}

			log.info("Business knowledge auto-embedding completed. Success: {}, Failed: {}", successCount,
					failureCount);
		}
		catch (Exception e) {
			log.error("Error during pending business knowledge auto-embedding", e);
		}
	}

	/**
	 * Auto-embed PENDING agent knowledge records on startup.
	 * <p>
	 * Agent knowledge embedding is async (event-driven via
	 * {@code AgentKnowledgeEmbeddingEvent}), so this method only triggers the embedding
	 * by publishing events. The actual embedding happens in the background via
	 * {@code AgentKnowledgeEventListener}.
	 */
	private void embedPendingAgentKnowledge(LocalDateTime pendingBefore) {
		try {
			var pendingKnowledge = agentKnowledgeMapper.selectPendingAndRecalled(pendingBefore)
				.stream()
				.filter(k -> !embeddingQueue.isQueued(k.getId()))
				.toList();

			if (pendingKnowledge.isEmpty()) {
				log.info("No pending agent knowledge to embed");
				return;
			}

			log.info("Found {} pending agent knowledge records, starting auto-embedding...", pendingKnowledge.size());

			int successCount = 0;
			int failureCount = 0;
			for (var knowledge : pendingKnowledge) {
				try {
					agentKnowledgeService.retryEmbedding(knowledge.getId());
					successCount++;
				}
				catch (Exception e) {
					failureCount++;
					log.error("Failed to auto-embed agent knowledge id={}: {}", knowledge.getId(), e.getMessage());
				}
			}

			log.info("Agent knowledge auto-embedding triggered. Success: {}, Failed: {}", successCount, failureCount);
		}
		catch (Exception e) {
			log.error("Error during pending agent knowledge auto-embedding", e);
		}
	}

	/**
	 * Clean up resources when the application shuts down. Implement the destroy method of
	 * the DisposableBean interface
	 */
	@Override
	public void destroy() {
		if (!executorService.isShutdown()) {
			log.info("Shutting down agent initialization executor service");
			executorService.shutdown();
		}
	}

}
