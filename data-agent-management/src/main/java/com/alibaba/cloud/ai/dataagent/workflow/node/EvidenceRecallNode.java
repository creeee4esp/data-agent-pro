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
package com.alibaba.cloud.ai.dataagent.workflow.node;

import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.enums.KnowledgeType;
import com.alibaba.cloud.ai.dataagent.enums.TextType;
import com.alibaba.cloud.ai.dataagent.dto.prompt.EvidenceQueryRewriteDTO;
import com.alibaba.cloud.ai.dataagent.entity.AgentKnowledge;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceMapper;
import com.alibaba.cloud.ai.dataagent.mapper.AgentKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.prompt.PromptHelper;
import com.alibaba.cloud.ai.dataagent.service.knowledge.AgentKnowledgeRetriever;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.service.vectorstore.AgentVectorStoreService;
import com.alibaba.cloud.ai.dataagent.util.*;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;

@Slf4j
@Component
@AllArgsConstructor
public class EvidenceRecallNode implements NodeAction {

	private final LlmService llmService;

	private final AgentVectorStoreService vectorStoreService;

	private final JsonParseUtil jsonParseUtil;

	private final AgentKnowledgeMapper agentKnowledgeMapper;

	private final AgentKnowledgeRetriever agentKnowledgeRetriever;

	private final AgentDatasourceMapper agentDatasourceMapper;

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {

		// 从state中提取question和agentId
		String question = StateUtil.getStringValue(state, INPUT_KEY);
		String agentId = StateUtil.getStringValue(state, AGENT_ID);
		Assert.hasText(agentId, "Agent ID cannot be empty.");

		log.debug("Rewriting query before getting evidence in question: {}", question);
		log.debug("Agent ID: {}", agentId);

		String multiTurn = StateUtil.getStringValue(state, MULTI_TURN_CONTEXT, "(无)");

		// 构建查询重写提示
		// 不需要扩展为多个子查询，因为此时LLM不能理解不同公司的个性化业务知识，比如 PV,KMV等专业名词，扩展反而引入噪音。
		String prompt = PromptHelper.appendSteering(PromptHelper.buildEvidenceQueryRewritePrompt(multiTurn, question),
				StateUtil.getSteeringTexts(state));
		log.debug("Built evidence-query-rewrite prompt as follows \n {} \n", prompt);

		// 调用LLM进行查询重写
		Flux<ChatResponse> responseFlux = llmService.callUser(prompt);
		Sinks.Many<String> evidenceDisplaySink = Sinks.many().multicast().onBackpressureBuffer();

		final Map<String, Object> resultMap = new HashMap<>();
		Flux<GraphResponse<StreamingOutput>> generator = FluxUtil.createStreamingGenerator(this.getClass(), state,
				responseFlux,
				Flux.just(ChatResponseUtil.createResponse("正在查询重写以更好召回evidence..."),
						ChatResponseUtil.createPureResponse(TextType.JSON.getStartSign())),
				Flux.just(ChatResponseUtil.createPureResponse(TextType.JSON.getEndSign()),
						ChatResponseUtil.createResponse("\n查询重写完成！")),
				result -> {
					resultMap.putAll(getEvidences(result, agentId, evidenceDisplaySink));
					return resultMap;
				});

		Flux<GraphResponse<StreamingOutput>> evidenceFlux = FluxUtil.createStreamingGenerator(this.getClass(), state,
				evidenceDisplaySink.asFlux().map(ChatResponseUtil::createPureResponse), Flux.empty(), Flux.empty(),
				result -> resultMap);
		return Map.of(EVIDENCE, generator.concatWith(evidenceFlux));
	}

	private Map<String, Object> getEvidences(String llmOutput, String agentId, Sinks.Many<String> sink) {
		try {
			String standaloneQuery = extractStandaloneQuery(llmOutput);

			if (null == standaloneQuery || standaloneQuery.isEmpty()) {
				log.debug("No standalone query from LLM output");
				sink.tryEmitNext("未能进行查询重写！\n");
				return Map.of(EVIDENCE, "无", EVIDENCE_ITEMS, List.of());
			}

			// 输出重写后的查询
			outputRewrittenQuery(standaloneQuery, sink);

			// 获取业务知识和智能体知识文档
			Integer activeDatasourceId = agentDatasourceMapper
				.selectActiveDatasourceIdByAgentId(Long.valueOf(agentId));
			DocumentRetrievalResult retrievalResult = retrieveDocuments(agentId, standaloneQuery, activeDatasourceId);

			// 检查是否有证据文档
			if (retrievalResult.allDocuments().isEmpty()) {
				log.debug("No evidence documents found for agent: {} with query: {}", agentId, standaloneQuery);
				sink.tryEmitNext("未找到证据！\n");
				return Map.of(EVIDENCE, "无", EVIDENCE_ITEMS, List.of());
			}

			// 构建证据内容；顺带记下智能体知识的标题，供知识记录使用
			Map<Integer, String> agentKnowledgeTitles = new HashMap<>();
			String evidence = buildFormattedEvidenceContent(retrievalResult.businessTermDocuments(),
					retrievalResult.agentKnowledgeDocuments(), agentKnowledgeTitles);
			log.debug("Evidence content built as follows \n {} \n", evidence);
			// 输出证据内容
			outputEvidenceContent(retrievalResult.allDocuments(), sink);

			// 返回结果
			return Map.of(EVIDENCE, evidence, EVIDENCE_ITEMS, evidenceItems(retrievalResult.businessTermDocuments(),
					retrievalResult.agentKnowledgeDocuments(), agentKnowledgeTitles));
		}
		catch (Exception e) {
			log.error("Error occurred while getting evidences", e);
			sink.tryEmitError(e);
			return Map.of(EVIDENCE, "", EVIDENCE_ITEMS, List.of());
		}
		finally {
			sink.tryEmitComplete();
		}
	}

	/**
	 * 这一轮用到的知识，只存能找回知识的标识（spec 4.1）：业务知识 {kind, id, name}，智能体知识 {kind, type, id, name,
	 * chunkId}。缺 id 的文档跳过。
	 */
	static List<Map<String, Object>> evidenceItems(List<Document> businessTermDocuments,
			List<Document> agentKnowledgeDocuments, Map<Integer, String> agentKnowledgeTitles) {
		List<Map<String, Object>> items = new ArrayList<>();
		for (Document doc : businessTermDocuments) {
			Object id = doc.getMetadata().get(DocumentMetadataConstant.DB_BUSINESS_TERM_ID);
			Long termId = id instanceof Number number ? Long.valueOf(number.longValue())
					: id != null && id.toString().matches("\\d+") ? Long.valueOf(id.toString()) : null;
			if (termId == null) {
				continue;
			}
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("kind", DocumentMetadataConstant.BUSINESS_TERM);
			item.put("id", termId);
			item.put("name", businessTermName(doc.getText()));
			items.add(item);
		}
		for (Document doc : agentKnowledgeDocuments) {
			Map<String, Object> metadata = doc.getMetadata();
			Object id = metadata.get(DocumentMetadataConstant.DB_AGENT_KNOWLEDGE_ID);
			if (!(id instanceof Number number)) {
				continue;
			}
			String type = (String) metadata.get(DocumentMetadataConstant.CONCRETE_AGENT_KNOWLEDGE_TYPE);
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("kind", DocumentMetadataConstant.AGENT_KNOWLEDGE);
			item.put("type", type);
			item.put("id", number.intValue());
			item.put("name", agentKnowledgeTitles.getOrDefault(number.intValue(), ""));
			if (!KnowledgeType.FAQ.getCode().equals(type) && !KnowledgeType.QA.getCode().equals(type)) {
				// 文档召回的是父块；没有父子分块的旧数据用文档 id
				Object parentId = metadata.get(DocumentMetadataConstant.PARENT_ID);
				item.put("chunkId", parentId != null ? parentId.toString() : doc.getId());
			}
			items.add(item);
		}
		return items;
	}

	/** 业务知识文档的正文是 "业务名词: X, 说明: …, 同义词: …"（DocumentConverterUtil），取出 X */
	static String businessTermName(String text) {
		if (text == null) {
			return "";
		}
		String prefix = "业务名词: ";
		int start = text.startsWith(prefix) ? prefix.length() : 0;
		int end = text.indexOf(", 说明: ", start);
		return (end > start ? text.substring(start, end) : text.substring(start)).strip();
	}

	private void outputRewrittenQuery(String standaloneQuery, Sinks.Many<String> sink) {
		sink.tryEmitNext("重写后查询：\n");
		sink.tryEmitNext(standaloneQuery + "\n");
		log.debug("Using standalone query for evidence recall: {}", standaloneQuery);
		sink.tryEmitNext("正在获取证据...");
	}

	private DocumentRetrievalResult retrieveDocuments(String agentId, String standaloneQuery,
			Integer activeDatasourceId) {
		// 业务知识只召回当前启用数据源；无启用数据源时跳过，不影响智能体知识
		List<Document> businessTermDocuments = activeDatasourceId == null ? List.of()
				: retrieveDocuments(agentId, standaloneQuery, DocumentMetadataConstant.BUSINESS_TERM,
						activeDatasourceId);

		// 获取智能体知识文档
		List<Document> agentKnowledgeDocuments = retrieveDocuments(agentId, standaloneQuery,
				DocumentMetadataConstant.AGENT_KNOWLEDGE, null);

		// 合并所有证据文档
		List<Document> allDocuments = new ArrayList<>();
		if (!businessTermDocuments.isEmpty())
			allDocuments.addAll(businessTermDocuments);
		if (!agentKnowledgeDocuments.isEmpty())
			allDocuments.addAll(agentKnowledgeDocuments);

		// 添加文档检索日志
		log.info("Retrieved documents for agent {}: {} business term docs, {} agent knowledge docs, total {} docs",
				agentId, businessTermDocuments.size(), agentKnowledgeDocuments.size(), allDocuments.size());

		return new DocumentRetrievalResult(businessTermDocuments, agentKnowledgeDocuments, allDocuments);
	}

	private List<Document> retrieveDocuments(String agentId, String standaloneQuery, String vectorType,
			Integer datasourceId) {
		try {
			// 智能体知识：父子分块的子块展开成父块；没有父子分块时与原来一样取前 topK 条
			List<Document> documents = DocumentMetadataConstant.AGENT_KNOWLEDGE.equals(vectorType)
					? agentKnowledgeRetriever.retrieve(agentId, standaloneQuery)
					: vectorStoreService.getDocumentsForAgent(agentId, standaloneQuery, vectorType, datasourceId);
			return documents == null ? List.of() : List.copyOf(documents);
		}
		catch (Exception e) {
			log.warn("Failed to retrieve {} documents for agent {}; continuing with other evidence sources", vectorType,
					agentId, e);
			return List.of();
		}
	}

	// 构建证据内容，输出格式
	// 1. [来源: 2025Q3报告-销售数据.md] ...华东地区的增长主要来自于核心用户...
	// 2. [来源: 客服FAQ] Q: 退款怎么算? A: 只统计已入库退货...
	private String buildFormattedEvidenceContent(List<Document> businessTermDocuments,
			List<Document> agentKnowledgeDocuments, Map<Integer, String> agentKnowledgeTitles) {
		// 构建业务知识内容
		String businessKnowledgeContent = buildBusinessKnowledgeContent(businessTermDocuments);

		// 构建智能体知识内容
		String agentKnowledgeContent = buildAgentKnowledgeContent(agentKnowledgeDocuments, agentKnowledgeTitles);

		// 使用PromptHelper的模板方法进行渲染
		String businessPrompt = PromptHelper.buildBusinessKnowledgePrompt(businessKnowledgeContent);
		String agentPrompt = PromptHelper.buildAgentKnowledgePrompt(agentKnowledgeContent);

		// 添加证据构建日志
		log.info("Building evidence content: business knowledge length {}, agent knowledge length {}",
				businessKnowledgeContent.length(), agentKnowledgeContent.length());

		// 拼接业务知识和智能体知识作为证据
		return businessKnowledgeContent.isEmpty() && agentKnowledgeContent.isEmpty() ? "无"
				: businessPrompt + (agentKnowledgeContent.isEmpty() ? "" : "\n\n" + agentPrompt);
	}

	private String buildBusinessKnowledgeContent(List<Document> businessTermDocuments) {
		if (businessTermDocuments.isEmpty()) {
			return "";
		}

		StringBuilder result = new StringBuilder();

		// 直接使用Document的完整内容，每行一个Document
		for (Document doc : businessTermDocuments) {
			result.append(doc.getText()).append("\n");
		}

		return result.toString();
	}

	private String buildAgentKnowledgeContent(List<Document> agentKnowledgeDocuments, Map<Integer, String> titles) {
		if (agentKnowledgeDocuments.isEmpty()) {
			return "";
		}

		StringBuilder result = new StringBuilder();

		for (int i = 0; i < agentKnowledgeDocuments.size(); i++) {
			Document doc = agentKnowledgeDocuments.get(i);
			Map<String, Object> metadata = doc.getMetadata();
			String knowledgeType = (String) metadata.get(DocumentMetadataConstant.CONCRETE_AGENT_KNOWLEDGE_TYPE);

			// 根据知识类型调用不同的处理方法
			if (KnowledgeType.FAQ.getCode().equals(knowledgeType) || KnowledgeType.QA.getCode().equals(knowledgeType)) {
				processFaqOrQaKnowledge(doc, i, result, titles);
			}
			else {
				processDocumentKnowledge(doc, i, result, titles);
			}
		}

		return result.toString();
	}

	/**
	 * 处理FAQ或QA类型的知识
	 */
	private void processFaqOrQaKnowledge(Document doc, int index, StringBuilder result, Map<Integer, String> titles) {
		Map<String, Object> metadata = doc.getMetadata();
		String content = doc.getText();
		Integer knowledgeId = ((Number) metadata.get(DocumentMetadataConstant.DB_AGENT_KNOWLEDGE_ID)).intValue();
		String knowledgeType = (String) metadata.get(DocumentMetadataConstant.CONCRETE_AGENT_KNOWLEDGE_TYPE);

		log.debug("Processing {} type knowledge with id: {}", knowledgeType, knowledgeId);

		if (knowledgeId != null) {
			try {
				AgentKnowledge knowledge = agentKnowledgeMapper.selectById(knowledgeId);
				if (knowledge != null) {
					String title = knowledge.getTitle();
					titles.put(knowledgeId, title);
					// 格式：[来源: xxx] Q: xxx A: xxx
					result.append(index + 1).append(". [来源: ");
					result.append(title.isEmpty() ? "知识库" : title);
					result.append("] Q: ").append(content).append(" A: ").append(knowledge.getContent()).append("\n");

					log.debug("Successfully processed {} knowledge with title: {}", knowledgeType, title);
				}
				else {
					log.warn("Knowledge not found for id: {}", knowledgeId);
				}
			}
			catch (Exception e) {
				log.error("Error getting knowledge by id: {}", knowledgeId, e);
				// 如果获取失败，使用原始内容
				result.append(index + 1).append(". [来源: 知识库] ").append(content).append("\n");
			}
		}
		else {
			// 如果没有知识ID，使用原始内容
			log.error("No knowledge id found for agent knowledge document: {}", doc.getId());
			result.append(index + 1).append(". [来源: 知识库] ").append(content).append("\n");
		}
	}

	/**
	 * 处理DOCUMENT类型的知识
	 */
	private void processDocumentKnowledge(Document doc, int index, StringBuilder result, Map<Integer, String> titles) {
		Map<String, Object> metadata = doc.getMetadata();
		String content = doc.getText();
		Integer knowledgeId = ((Number) metadata.get(DocumentMetadataConstant.DB_AGENT_KNOWLEDGE_ID)).intValue();
		String knowledgeType = (String) metadata.get(DocumentMetadataConstant.CONCRETE_AGENT_KNOWLEDGE_TYPE);
		String title = "";
		String sourceFilename = "";

		log.debug("Processing {} type knowledge with id: {}", knowledgeType, knowledgeId);

		if (knowledgeId != null) {
			try {
				AgentKnowledge knowledge = agentKnowledgeMapper.selectById(knowledgeId);
				if (knowledge != null) {
					title = knowledge.getTitle();
					titles.put(knowledgeId, title);
					sourceFilename = knowledge.getSourceFilename();

					log.debug("Successfully processed {} knowledge with title: {}, source file: {}", knowledgeType,
							title, sourceFilename);
				}
				else {
					log.warn("Knowledge not found for id: {}", knowledgeId);
				}
			}
			catch (Exception e) {
				log.error("Error getting knowledge by id: {}", knowledgeId, e);
			}
		}

		// 构建来源信息，格式为"标题-文件名"
		String sourceInfo = title.isEmpty() ? "文档" : title;
		if (!sourceFilename.isEmpty()) {
			sourceInfo += "-" + sourceFilename;
		}

		result.append(index + 1).append(". [来源: ");
		result.append(sourceInfo);
		result.append("] ").append(content).append("\n");
	}

	private void outputEvidenceContent(List<Document> allDocuments, Sinks.Many<String> sink) {
		if (allDocuments.isEmpty()) {
			return;
		}

		log.info("Outputting evidence content for {} documents", allDocuments.size());
		sink.tryEmitNext("已找到 " + allDocuments.size() + " 条相关证据文档，如下是文档的部分信息\n");

		// 只输出文档的摘要信息，而不是完整内容
		for (int i = 0; i < allDocuments.size(); i++) {
			Document doc = allDocuments.get(i);
			String content = doc.getText();

			// 限制每个文档摘要的长度，最多显示100个字符
			String summary = content.length() > 100 ? content.substring(0, 100) + "..." : content;

			sink.tryEmitNext(String.format("证据%d: %s\n", i + 1, summary));
		}
	}

	private record DocumentRetrievalResult(List<Document> businessTermDocuments, List<Document> agentKnowledgeDocuments,
			List<Document> allDocuments) {
	}

	private String extractStandaloneQuery(String llmOutput) {
		EvidenceQueryRewriteDTO evidenceQueryRewriteDTO;
		try {
			String content = MarkdownParserUtil.extractText(llmOutput.trim());
			evidenceQueryRewriteDTO = jsonParseUtil.tryConvertToObject(content, EvidenceQueryRewriteDTO.class);
			log.debug("For getting evidence, successfully parsed EvidenceQueryRewriteDTO from LLM response: {}",
					evidenceQueryRewriteDTO);
			return evidenceQueryRewriteDTO.getStandaloneQuery();
		}
		catch (Exception e) {
			log.error("Failed to parse EvidenceQueryRewriteDTO from LLM response", e);
		}
		return null;
	}

}
