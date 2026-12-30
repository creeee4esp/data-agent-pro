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
package com.alibaba.cloud.ai.dataagent.workflow.node;

import com.alibaba.cloud.ai.dataagent.constant.DocumentMetadataConstant;
import com.alibaba.cloud.ai.dataagent.dto.datasource.SqlRetryDto;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 证据召回记下的知识标识（stop-explain spec 4.1），以及 SQL 生成交给说明节点的细节 */
class EvidenceItemsTest {

	@Test
	void recordsIdentifiersOnly() {
		Document term = new Document("业务名词: GMV, 说明: 已支付订单金额, 同义词: 成交额",
				Map.of(DocumentMetadataConstant.DB_BUSINESS_TERM_ID, 12));
		Document faq = new Document("退款怎么算", Map.of(DocumentMetadataConstant.DB_AGENT_KNOWLEDGE_ID, 3,
				DocumentMetadataConstant.CONCRETE_AGENT_KNOWLEDGE_TYPE, "FAQ"));
		Document chunk = new Document("订单分析要排除测试订单",
				Map.of(DocumentMetadataConstant.DB_AGENT_KNOWLEDGE_ID, 5,
						DocumentMetadataConstant.CONCRETE_AGENT_KNOWLEDGE_TYPE, "DOCUMENT",
						DocumentMetadataConstant.PARENT_ID, "p-1"));
		Document noId = new Document("x", Map.of());

		List<Map<String, Object>> items = EvidenceRecallNode.evidenceItems(List.of(term, noId),
				List.of(faq, chunk, noId), Map.of(3, "退款FAQ", 5, "订单分析规范"));

		assertEquals(3, items.size());
		assertEquals(Map.of("kind", "businessTerm", "id", 12L, "name", "GMV"), items.get(0));
		assertEquals(Map.of("kind", "agentKnowledge", "type", "FAQ", "id", 3, "name", "退款FAQ"), items.get(1));
		assertEquals(Map.of("kind", "agentKnowledge", "type", "DOCUMENT", "id", 5, "name", "订单分析规范", "chunkId", "p-1"),
				items.get(2));
	}

	@Test
	void businessTermNameIsParsedFromTheDocumentText() {
		assertEquals("GMV", EvidenceRecallNode.businessTermName("业务名词: GMV, 说明: 无, 同义词: 无"));
		assertEquals("只有名词", EvidenceRecallNode.businessTermName("业务名词: 只有名词"));
		assertEquals("", EvidenceRecallNode.businessTermName(null));
	}

	@Test
	void sqlStopDetailNamesTheStepAndTheLastFailure() {
		assertEquals("第 2 步：统计复购率\n最后一次执行报错：Unknown column 'x'",
				SqlGenerateNode.stopDetail(2, "统计复购率", SqlRetryDto.sqlExecute("Unknown column 'x'")));
		assertEquals("第 1 步：统计", SqlGenerateNode.stopDetail(1, "统计", SqlRetryDto.empty()));
	}

}
