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
import com.alibaba.cloud.ai.dataagent.entity.BusinessKnowledge;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.util.JsonParseUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AnnotationGeneratorTest {

	private LlmService llmService;

	private AnnotationGenerator generator;

	@BeforeEach
	void setUp() {
		llmService = mock(LlmService.class);
		when(llmService.toStringFlux(org.mockito.ArgumentMatchers.any())).thenCallRealMethod();
		JsonParseUtil jsonParseUtil = new JsonParseUtil(llmService);
		generator = new AnnotationGenerator(llmService, jsonParseUtil);
	}

	private void reply(String... texts) {
		var stub = when(llmService.call(anyString(), anyString()));
		for (String text : texts) {
			stub = stub.thenReturn(Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(text))))));
		}
	}

	private static TableInfoBO table(int columns) {
		List<ColumnInfoBO> list = new ArrayList<>();
		for (int i = 0; i < columns; i++) {
			list.add(ColumnInfoBO.builder().name("c" + i).type("INT").build());
		}
		return TableInfoBO.builder().name("dwd_trade_pay_di").columns(list).build();
	}

	private static AnnotationGenerator.TableContext context(TableInfoBO table, int perCall) {
		BusinessKnowledge knowledge = BusinessKnowledge.builder().businessTerm("实付金额").description("用户实际支付").build();
		return new AnnotationGenerator.TableContext(table, Map.of("c0", ColumnProfile.of(List.of("12.50"))),
				"业务领域：零售电商", List.of("- dwd_trade_pay_di.c1 引用 user_info.user_id"), List.of(),
				List.of(new KnowledgeMatcher.Match(knowledge, 2, Map.of("c0", 2))), perCall, true);
	}

	@Test
	void promptCarriesTheContextAndSplitsSystemFromUser() {
		reply("""
				<think>{"x":1}</think>```json
				{"table":{"description":"支付明细","grain":"一次支付","synonyms":["支付流水"],"evidence":["表名"]},
				 "columns":[{"name":"c0","description":"实付金额","role":"measure","synonyms":["c0","付款"],"evidence":["业务知识：实付金额"]},
				            {"name":"c1","description":"用户","role":"FOREIGN_KEY"},
				            {"name":"zz","description":"不存在的列"}]}
				```""");

		AnnotationOutput.TableResult result = generator.generate(context(table(2), 60));

		ArgumentCaptor<String> system = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<String> user = ArgumentCaptor.forClass(String.class);
		verify(llmService).call(system.capture(), user.capture());
		assertThat(system.getValue()).contains("不要编造").doesNotContain("=== 用户输入 ===").doesNotContain("{table_name}");
		assertThat(user.getValue()).contains("表名：dwd_trade_pay_di")
			.contains("dwd_ 前缀：明细层")
			.contains("引用 user_info.user_id")
			.contains("- 实付金额：用户实际支付")
			.contains("业务领域：零售电商")
			.contains("样本 12.50");
		assertThat(result.getTable().getDescription()).isEqualTo("支付明细");
		assertThat(result.getColumns()).extracting(AnnotationOutput.ColumnPart::getName).containsExactly("c0", "c1");
		assertThat(result.getColumns().get(0).getRole()).isEqualTo("MEASURE");
		assertThat(result.getColumns().get(0).getSynonyms()).containsExactly("付款");
	}

	@Test
	void wideTablesAreGeneratedInBatches() {
		reply("{\"table\":{\"description\":\"宽表\"},\"columns\":[{\"name\":\"c0\",\"description\":\"a\"},{\"name\":\"c1\",\"description\":\"b\"}]}",
				"{\"table\":null,\"columns\":[{\"name\":\"c2\",\"description\":\"c\"}]}");

		AnnotationOutput.TableResult result = generator.generate(context(table(3), 2));

		verify(llmService, times(2)).call(anyString(), anyString());
		assertThat(result.getTable().getDescription()).isEqualTo("宽表");
		assertThat(result.getColumns()).extracting(AnnotationOutput.ColumnPart::getName)
			.containsExactly("c0", "c1", "c2");
	}

	@Test
	void retriesOnceThenFailsWhenNoColumnMatches() {
		reply("{\"columns\":[{\"name\":\"other\",\"description\":\"x\"}]}",
				"{\"columns\":[{\"name\":\"c0\",\"description\":\"第二次对了\"}]}");
		assertThat(generator.generate(context(table(1), 60)).getColumns()).hasSize(1);

		reply("{\"columns\":[]}", "{\"columns\":[]}");
		assertThatThrownBy(() -> generator.generate(context(table(1), 60))).hasMessageContaining("对不上");
	}

	@Test
	void databaseInferenceIsParsedAndFailuresReturnNull() {
		reply("{\"domain\":\"零售电商数据仓库\",\"conventions\":[\"dwd_ 前缀是明细层\"],\"abbreviations\":{\"cst\":\"客户\"}}");
		AnnotationOutput.DatabaseResult result = generator.inferDatabase(List.of("dwd_order", "dim_cst"),
				List.of(table(1)), List.of("实付金额"));
		assertThat(result.getDomain()).isEqualTo("零售电商数据仓库");
		assertThat(result.getAbbreviations()).containsEntry("cst", "客户");
		assertThat(AnnotationPipeline
			.summaryText("{\"domain\":\"零售\",\"conventions\":[\"a\"],\"abbreviations\":{\"cst\":\"客户\"}}"))
			.isEqualTo("业务领域：零售\n命名约定：a\n常见缩写：cst=客户");

		when(llmService.call(anyString(), anyString())).thenThrow(new IllegalStateException("model down"));
		assertThat(generator.inferDatabase(List.of("t"), List.of(), List.of())).isNull();
	}

	@Test
	void sampleEvenlyKeepsOrder() {
		List<String> items = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			items.add("t" + i);
		}
		assertThat(AnnotationGenerator.sampleEvenly(items, 5)).containsExactly("t0", "t2", "t4", "t6", "t8");
		assertThat(AnnotationGenerator.sampleEvenly(items, 20)).hasSize(10);
	}

}
