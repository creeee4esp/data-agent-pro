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

import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.dto.search.AgentSearchRequest;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AgentVectorStoreServiceImplTest {

	@Mock
	private VectorStore vectorStore;

	@Mock
	private DynamicFilterService dynamicFilterService;

	private DataAgentProperties dataAgentProperties;

	private AgentVectorStoreServiceImpl service;

	@BeforeEach
	void setUp() {
		dataAgentProperties = new DataAgentProperties();
		DataAgentProperties.VectorStoreProperties vsProps = new DataAgentProperties.VectorStoreProperties();
		vsProps.setDefaultTopkLimit(10);
		vsProps.setDefaultSimilarityThreshold(0.5);
		vsProps.setEnableHybridSearch(false);
		vsProps.setBatchDelTopkLimit(100);
		dataAgentProperties.setVectorStore(vsProps);

		service = new AgentVectorStoreServiceImpl(vectorStore, Optional.empty(), dataAgentProperties,
				dynamicFilterService);
	}

	@Test
	void search_emptyAgentId_throws() {
		AgentSearchRequest request = AgentSearchRequest.builder()
			.agentId("")
			.docVectorType("KNOWLEDGE")
			.query("test")
			.topK(10)
			.similarityThreshold(0.5)
			.build();

		assertThrows(IllegalArgumentException.class, () -> service.search(request));
	}

	@Test
	void search_nullFilter_returnsEmpty() {
		when(dynamicFilterService.buildDynamicFilter("1", "KNOWLEDGE", false, null)).thenReturn(null);

		AgentSearchRequest request = AgentSearchRequest.builder()
			.agentId("1")
			.docVectorType("KNOWLEDGE")
			.query("test")
			.topK(10)
			.similarityThreshold(0.5)
			.build();

		List<Document> result = service.search(request);
		assertTrue(result.isEmpty());
	}

	@Test
	void search_withFilter_delegatesToVectorStore() {
		FilterExpressionBuilder b = new FilterExpressionBuilder();
		Filter.Expression filter = b.eq("agentId", "1").build();
		when(dynamicFilterService.buildDynamicFilter("1", "KNOWLEDGE", false, null)).thenReturn(filter);
		when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

		AgentSearchRequest request = AgentSearchRequest.builder()
			.agentId("1")
			.docVectorType("KNOWLEDGE")
			.query("test")
			.topK(10)
			.similarityThreshold(0.5)
			.build();

		List<Document> result = service.search(request);
		assertNotNull(result);
		verify(vectorStore).similaritySearch(any(SearchRequest.class));
	}

	@Test
	void addDocuments_nullAgentId_throws() {
		assertThrows(IllegalArgumentException.class, () -> service.addDocuments(null, List.of(new Document("test"))));
	}

	@Test
	void addDocuments_emptyDocuments_throws() {
		assertThrows(IllegalArgumentException.class, () -> service.addDocuments("1", Collections.emptyList()));
	}

	@Test
	void addDocuments_withTableType_requiresDatasourceId() {
		Map<String, Object> meta = new HashMap<>();
		meta.put("vectorType", "table");
		meta.put("datasourceId", "1");
		Document doc = new Document("table content", meta);

		service.addDocuments("1", List.of(doc));
		verify(vectorStore).add(anyList());
	}

	@Test
	void addDocuments_writesInBatchesOfWriteBatchSize() {
		dataAgentProperties.getVectorStore().setWriteBatchSize(2);
		List<Document> docs = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			Map<String, Object> meta = new HashMap<>();
			meta.put("vectorType", "table");
			meta.put("datasourceId", "1");
			docs.add(new Document("table " + i, meta));
		}

		service.addDocuments("1", docs);

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<Document>> captor = ArgumentCaptor.forClass(List.class);
		verify(vectorStore, times(3)).add(captor.capture());
		assertEquals(Arrays.asList(2, 2, 1),
				captor.getAllValues().stream().map(List::size).collect(java.util.stream.Collectors.toList()));
	}

	@Test
	void addDocuments_withKnowledgeType_requiresAgentId() {
		Map<String, Object> meta = new HashMap<>();
		meta.put("vectorType", "businessTerm");
		meta.put("agentId", "1");
		Document doc = new Document("knowledge content", meta);

		service.addDocuments("1", List.of(doc));
		verify(vectorStore).add(anyList());
	}

	@Test
	void addDocuments_knowledgeType_mismatchedAgentId_throws() {
		Map<String, Object> meta = new HashMap<>();
		meta.put("vectorType", "businessTerm");
		meta.put("agentId", "2");
		Document doc = new Document("content", meta);

		assertThrows(IllegalArgumentException.class, () -> service.addDocuments("1", List.of(doc)));
	}

	@Test
	void deleteDocumentsByVectorType_delegates() throws Exception {
		Boolean result = service.deleteDocumentsByVectorType("1", "KNOWLEDGE");
		assertTrue(result);
		ArgumentCaptor<String> filterCaptor = ArgumentCaptor.forClass(String.class);
		verify(vectorStore).delete(filterCaptor.capture());
		assertTrue(filterCaptor.getValue().contains("agentId"));
		assertTrue(filterCaptor.getValue().contains("KNOWLEDGE"));
	}

	@Test
	void deleteDocumentsByMetadata_nonSimpleStore_usesFilterDelete() {
		Boolean result = service.deleteDocumentsByMetadata(Map.of("agentId", "1"));
		assertTrue(result);
		verify(vectorStore).delete(anyString());
	}

	@Test
	void deleteDocumentsByMetadata_agentScoped_acceptsImmutableMetadataWithoutMutation() {
		Map<String, Object> metadata = Map.of("knowledgeId", 7);

		Boolean result = service.deleteDocumentsByMetadata("1", metadata);

		assertTrue(result);
		assertEquals(Map.of("knowledgeId", 7), metadata);
		verify(vectorStore)
			.delete(argThat((String filter) -> filter.contains("knowledgeId") && filter.contains("agentId")));
	}

	@Test
	void getDocumentsForAgent_defaultParams() {
		when(dynamicFilterService.buildDynamicFilter(anyString(), anyString(), anyBoolean(), isNull())).thenReturn(null);

		List<Document> result = service.getDocumentsForAgent("1", "query", "KNOWLEDGE");
		assertTrue(result.isEmpty());
	}

	@Test
	void getDocumentsForAgent_customParams() {
		when(dynamicFilterService.buildDynamicFilter("1", "KNOWLEDGE", false, null)).thenReturn(null);

		List<Document> result = service.getDocumentsForAgent("1", "query", "KNOWLEDGE", 5, 0.8);
		assertTrue(result.isEmpty());
	}

	@Test
	void getDocumentsOnlyByFilter_nullFilter_throws() {
		assertThrows(IllegalArgumentException.class, () -> service.getDocumentsOnlyByFilter(null, 10));
	}

	@Test
	void hasTableDocuments_queriesInBatchesSoLargeSchemasDoNotHitClauseLimits() {
		List<String> tables = new ArrayList<>();
		for (int i = 0; i < 250; i++) {
			tables.add("t" + i);
		}
		AgentVectorStoreServiceImpl spy = spy(service);
		doAnswer(invocation -> {
			int limit = invocation.getArgument(1);
			assertTrue(limit <= AgentVectorStoreServiceImpl.TABLE_CHECK_BATCH_SIZE + 5, "batch too large: " + limit);
			List<Document> docs = new ArrayList<>();
			for (String name : tables) {
				docs.add(new Document(name, Map.of(DocumentMetadataConstant.NAME, name)));
			}
			return docs;
		}).when(spy).getDocumentsOnlyByFilter(any(), anyInt());

		spy.hasTableDocuments(1, tables);

		verify(spy, times(3)).getDocumentsOnlyByFilter(any(), anyInt());
	}

	@Test
	void hasTableDocuments_missingTableInAnyBatchMeansNotInitialized() {
		List<String> tables = new ArrayList<>();
		for (int i = 0; i < 150; i++) {
			tables.add("t" + i);
		}
		AgentVectorStoreServiceImpl spy = spy(service);
		// 第一批全部存在，第二批一张都没有
		doAnswer(invocation -> {
			List<Document> docs = new ArrayList<>();
			for (String name : tables.subList(0, AgentVectorStoreServiceImpl.TABLE_CHECK_BATCH_SIZE)) {
				docs.add(new Document(name, Map.of(DocumentMetadataConstant.NAME, name)));
			}
			return docs;
		}).doReturn(new ArrayList<Document>()).when(spy).getDocumentsOnlyByFilter(any(), anyInt());

		assertFalse(spy.hasTableDocuments(1, tables));
	}

}
