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

import com.alibaba.cloud.ai.dataagent.constant.Constant;
import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.dto.ModelConfigDTO;
import com.alibaba.cloud.ai.dataagent.entity.Agent;
import com.alibaba.cloud.ai.dataagent.entity.AgentDatasource;
import com.alibaba.cloud.ai.dataagent.entity.AgentKnowledge;
import com.alibaba.cloud.ai.dataagent.entity.BusinessKnowledge;
import com.alibaba.cloud.ai.dataagent.entity.SchemaInitJob;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.ApplicationArguments;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentStartupInitializationTest {

	@Mock
	private AgentService agentService;

	@Mock
	private AgentVectorStoreService agentVectorStoreService;

	@Mock
	private AgentDatasourceService agentDatasourceService;

	@Mock
	private BusinessKnowledgeService businessKnowledgeService;

	@Mock
	private AgentKnowledgeService agentKnowledgeService;

	@Mock
	private BusinessKnowledgeMapper businessKnowledgeMapper;

	@Mock
	private AgentKnowledgeMapper agentKnowledgeMapper;

	@Mock
	private ModelConfigDataService modelConfigDataService;

	@Mock
	private ExecutorService executorService;

	@Mock
	private ApplicationArguments applicationArguments;

	@Mock
	private SchemaInitJobService schemaInitJobService;

	private AgentStartupInitialization initialization;

	private KnowledgeEmbeddingQueue embeddingQueue;

	private DataAgentProperties properties;

	@BeforeEach
	void setUp() {
		// 部分用例不走 run()，这两个打桩用不到，设为 lenient
		lenient().doAnswer(invocation -> {
			invocation.<Runnable>getArgument(0).run();
			return null;
		}).when(executorService).execute(any(Runnable.class));
		lenient().when(agentService.findByStatus("published")).thenReturn(List.of());
		embeddingQueue = mock(KnowledgeEmbeddingQueue.class);
		properties = new DataAgentProperties();
		initialization = new AgentStartupInitialization(agentService, agentVectorStoreService, agentDatasourceService,
				businessKnowledgeService, agentKnowledgeService, businessKnowledgeMapper, agentKnowledgeMapper,
				modelConfigDataService, executorService, embeddingQueue, schemaInitJobService, properties);
	}

	@Test
	void run_withoutActiveEmbeddingModel_keepsPendingKnowledgeUntouched() {
		when(modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING)).thenReturn(null);

		initialization.run(applicationArguments);

		verify(businessKnowledgeMapper, never()).selectAll();
		verify(agentKnowledgeMapper, never()).selectPendingAndRecalled(any());
	}

	@Test
	void run_withActiveEmbeddingModel_checksBothPendingKnowledgeSources() {
		when(modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING)).thenReturn(ModelConfigDTO.builder().build());
		when(businessKnowledgeMapper.selectAll()).thenReturn(List.of());
		when(agentKnowledgeMapper.selectPendingAndRecalled(any())).thenReturn(List.of());

		initialization.run(applicationArguments);

		verify(businessKnowledgeMapper).selectAll();
		verify(agentKnowledgeMapper).selectPendingAndRecalled(any());
	}

	/** 启动时本进程没有排队中的任务：所有 PENDING 都要重新提交，不加时间条件。 */
	@Test
	void run_atStartup_recoversAllPendingRegardlessOfAge() {
		when(modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING)).thenReturn(ModelConfigDTO.builder().build());
		when(businessKnowledgeMapper.selectAll()).thenReturn(List.of());
		when(agentKnowledgeMapper.selectPendingAndRecalled(any())).thenReturn(List.of());
		LocalDateTime before = LocalDateTime.now();

		initialization.run(applicationArguments);

		ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
		verify(agentKnowledgeMapper).selectPendingAndRecalled(cutoff.capture());
		assertFalse(cutoff.getValue().isBefore(before), "startup must not apply the age guard");
	}

	/** 定时任务：只处理 PENDING 超过 pending-recovery-age 的，并跳过本进程里已在排队的（原来会每 5 分钟把排队中的全部重提一遍）。 */
	@Test
	void scheduledRecovery_appliesAgeGuardAndSkipsQueuedKnowledge() {
		when(modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING)).thenReturn(ModelConfigDTO.builder().build());
		when(businessKnowledgeMapper.selectAll()).thenReturn(List.of());
		when(agentKnowledgeMapper.selectPendingAndRecalled(any()))
			.thenReturn(List.of(knowledge(1, 1, 1), knowledge(2, 1, 1)));
		when(embeddingQueue.isQueued(1)).thenReturn(true);
		LocalDateTime upperBound = LocalDateTime.now().minusMinutes(10).plusSeconds(5);

		initialization.recoverPendingEmbeddings();

		ArgumentCaptor<LocalDateTime> cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
		verify(agentKnowledgeMapper).selectPendingAndRecalled(cutoff.capture());
		assertTrue(cutoff.getValue().isBefore(upperBound), "only PENDING older than 10 minutes");
		verify(agentKnowledgeService, never()).retryEmbedding(1);
		verify(agentKnowledgeService).retryEmbedding(2);
	}

	@Test
	void scheduledRecovery_skipsRecentPendingBusinessKnowledge() {
		when(modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING)).thenReturn(ModelConfigDTO.builder().build());
		BusinessKnowledge fresh = business(1L, 1L, 1, 0);
		fresh.setEmbeddingStatus(EmbeddingStatus.PENDING);
		fresh.setUpdatedTime(LocalDateTime.now());
		BusinessKnowledge stale = business(2L, 1L, 1, 0);
		stale.setEmbeddingStatus(EmbeddingStatus.PENDING);
		stale.setUpdatedTime(LocalDateTime.now().minusHours(1));
		when(businessKnowledgeMapper.selectAll()).thenReturn(List.of(fresh, stale));
		when(agentKnowledgeMapper.selectPendingAndRecalled(any())).thenReturn(List.of());

		initialization.recoverPendingEmbeddings();

		verify(businessKnowledgeService, never()).retryEmbedding(1L);
		verify(businessKnowledgeService).retryEmbedding(2L);
	}

	@Test
	void run_schemaExistsForActiveDatasource_skipsDuplicateInitialization() {
		Agent agent = Agent.builder().id(1L).name("published").status("published").build();
		AgentDatasource datasource = new AgentDatasource();
		datasource.setDatasourceId(3);
		datasource.setSelectTables(List.of("orders"));
		when(agentService.findByStatus("published")).thenReturn(List.of(agent));
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(datasource);
		when(agentVectorStoreService.hasTableDocuments(3, List.of("orders"))).thenReturn(true);
		when(modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING)).thenReturn(null);

		initialization.run(applicationArguments);

		verify(schemaInitJobService, never()).submit(any(), any(), any(), any(), any());
	}

	@Test
	void run_onlyBusinessDocumentsExist_initializesMissingSchemaForActiveDatasource() {
		Agent agent = Agent.builder().id(1L).name("published").status("published").build();
		AgentDatasource datasource = new AgentDatasource();
		datasource.setDatasourceId(3);
		datasource.setSelectTables(List.of("orders"));
		when(agentService.findByStatus("published")).thenReturn(List.of(agent));
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(datasource);
		when(agentVectorStoreService.hasTableDocuments(3, List.of("orders"))).thenReturn(false);
		when(schemaInitJobService.submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.STARTUP,
				SchemaInitJobStatus.Mode.INCREMENTAL))
			.thenReturn(new SchemaInitJobService.Submission(SchemaInitJob.builder().id(7L).build(), true));
		when(modelConfigDataService.getActiveConfigByType(ModelType.EMBEDDING)).thenReturn(null);

		initialization.run(applicationArguments);

		verify(schemaInitJobService).submit(1L, 3, List.of("orders"), SchemaInitJobStatus.Trigger.STARTUP,
				SchemaInitJobStatus.Mode.INCREMENTAL);
	}

	@Test
	void syncRecallFlags_updatesOncePerAgentTypeAndValueInsteadOfPerRow() {
		when(agentVectorStoreService.supportsMetadataUpdate()).thenReturn(true);
		when(businessKnowledgeMapper.selectAll()).thenReturn(List.of(business(1L, 1L, 1, 0), business(2L, 1L, 1, 0),
				business(3L, 1L, 0, 0), business(4L, 1L, 1, 1), business(5L, 1L, 1, 0, null)));
		when(agentKnowledgeMapper.selectForRecallSync())
			.thenReturn(List.of(knowledge(20001, 1, 1), knowledge(20002, 1, 1), knowledge(5, 2, null)));

		initialization.syncRecallFlags();

		verify(agentVectorStoreService).updateKnowledgeMetadata("1", DocumentMetadataConstant.BUSINESS_TERM,
				DocumentMetadataConstant.DB_BUSINESS_TERM_ID, List.of(1L, 2L), Map.of(DocumentMetadataConstant.RECALL,
						true, Constant.DATASOURCE_ID, "10"));
		verify(agentVectorStoreService).updateKnowledgeMetadata("1", DocumentMetadataConstant.BUSINESS_TERM,
				DocumentMetadataConstant.DB_BUSINESS_TERM_ID, List.of(3L), Map.of(DocumentMetadataConstant.RECALL,
						false, Constant.DATASOURCE_ID, "10"));
		verify(agentVectorStoreService).updateRecallFlags("1", DocumentMetadataConstant.AGENT_KNOWLEDGE,
				DocumentMetadataConstant.DB_AGENT_KNOWLEDGE_ID, List.of(20001, 20002), true);
		verify(agentVectorStoreService).updateRecallFlags("2", DocumentMetadataConstant.AGENT_KNOWLEDGE,
				DocumentMetadataConstant.DB_AGENT_KNOWLEDGE_ID, List.of(5), true);
		verify(agentVectorStoreService, never()).updateMetadata(any(), any());
	}

	private static BusinessKnowledge business(Long id, Long agentId, Integer isRecall, Integer isDeleted) {
		return business(id, agentId, isRecall, isDeleted, 10L);
	}

	private static BusinessKnowledge business(Long id, Long agentId, Integer isRecall, Integer isDeleted,
			Long datasourceId) {
		BusinessKnowledge k = new BusinessKnowledge();
		k.setId(id);
		k.setAgentId(agentId);
		k.setDatasourceId(datasourceId);
		k.setIsRecall(isRecall);
		k.setIsDeleted(isDeleted);
		return k;
	}

	private static AgentKnowledge knowledge(Integer id, Integer agentId, Integer isRecall) {
		AgentKnowledge k = new AgentKnowledge();
		k.setId(id);
		k.setAgentId(agentId);
		k.setIsRecall(isRecall);
		return k;
	}

}
