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
package com.alibaba.cloud.ai.dataagent.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ResultSetBO;
import com.alibaba.cloud.ai.dataagent.connector.accessor.Accessor;
import com.alibaba.cloud.ai.dataagent.dto.prompt.SqlGenerationDTO;
import com.alibaba.cloud.ai.dataagent.service.nl2sql.Nl2SqlService;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaService;
import com.alibaba.cloud.ai.dataagent.service.schemalink.LinkDiagnostics;
import com.alibaba.cloud.ai.dataagent.service.schemalink.LinkedSchema;
import com.alibaba.cloud.ai.dataagent.service.schemalink.SchemaLinker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;

class BenchmarkEvidenceTest {

	private static Stream<Arguments> evidenceCases() {
		// 原题提示、是否提供、检索结果（null 表示不检索）、选表和生成应看到的证据、报告来源
		return Stream.of(Arguments.of("hint", true, null, "hint", "question"),
				Arguments.of("hint", false, null, "", "none"),
				Arguments.of("hint", true, "kb", "hint\nkb", "both"),
				Arguments.of("hint", false, "kb", "kb", "retrieved"),
				Arguments.of("hint", false, "无", "", "none"),
				Arguments.of("hint", true, "  ", "hint", "question"),
				Arguments.of("  ", true, "kb", "kb", "retrieved"),
				Arguments.of(null, true, null, "", "none"));
	}

	@ParameterizedTest
	@MethodSource("evidenceCases")
	void bothRunnersRespectEvidencePolicyIncludingSqlRepair(String hint, boolean include, String recalled,
			String expected, String source) throws Exception {
		BenchmarkQuestion q = new BenchmarkQuestion();
		q.setQuestion("订单有多少笔？");
		q.setEvidence(hint);
		q.setGoldSql("SELECT COUNT(*) AS n FROM orders");
		q.setAcceptableTableSets(List.of(Set.of("orders")));
		boolean hasHint = hint != null && !hint.isBlank();
		SchemaLinker linker = request -> {
			assertEquals(q.getQuestion(), request.getCanonicalQuery());
			assertEquals(include && hasHint ? hint : "", request.getEvidence());
			return new LinkedSchema(List.of(), List.of(), new LinkDiagnostics("test", 0));
		};
		SchemaRecallBenchmarkIT.runQuestions(linker, List.of(q), include);

		Function<String, String> retrieve = recalled == null ? null : question -> {
			assertEquals(q.getQuestion(), question);
			return recalled;
		};
		DbConfigBO db = DbConfigBO.builder().schema("test").dialectType("mysql").build();
		Nl2SqlService sql = mock(Nl2SqlService.class);
		when(sql.fineSelect(any(), anyString(), anyString(), isNull(), eq(db), any())).thenReturn(Flux.empty());
		String initialSql = "SELECT missing FROM orders";
		when(sql.generateSql(any())).thenReturn(Flux.just(initialSql)).thenReturn(Flux.just(q.getGoldSql()));
		when(sql.sqlTrim(anyString())).thenCallRealMethod();
		Accessor accessor = mock(Accessor.class);
		ResultSetBO result = ResultSetBO.builder().column(List.of("n")).data(List.of(Map.of("n", "1"))).build();
		when(accessor.executeSqlAndReturnObject(eq(db), any())).thenThrow(new SQLException("unknown column"))
			.thenReturn(result);

		Map<String, Object> row = EndToEndBenchmarkIT.runQuestion(q, linker, mock(SchemaService.class), sql, db,
				accessor, null, include, retrieve);

		assertEquals(true, row.get("exStrict"), row::toString);
		assertEquals(hint, q.getEvidence());
		assertEquals(hasHint, row.get("hasQuestionEvidence"));
		assertEquals(source, row.get("evidenceSource"));
		assertEquals(recalled, row.get("recalledEvidence"));
		verify(sql).fineSelect(any(), eq(q.getQuestion()), eq(expected), isNull(), eq(db), any());
		ArgumentCaptor<SqlGenerationDTO> calls = ArgumentCaptor.forClass(SqlGenerationDTO.class);
		verify(sql, times(2)).generateSql(calls.capture());
		for (SqlGenerationDTO dto : calls.getAllValues()) {
			assertEquals(expected.isEmpty() ? "无" : expected, dto.getEvidence());
		}
		assertEquals(initialSql, calls.getValue().getSql());
	}

	@Test
	void groupByOriginalHintEvenWhenDisabledOrRecallFails() {
		List<Map<String, Object>> rows = List.of(
				Map.of("hasQuestionEvidence", true, "tags", List.of("metric"), "evidenceSource", "none", "ex", true),
				Map.of("hasQuestionEvidence", true, "tags", List.of("metric"), "failStage", "recall", "ex", false),
				Map.of("hasQuestionEvidence", false, "tags", List.of(), "evidenceSource", "retrieved", "ex", true));

		JsonNode summary = new ObjectMapper().valueToTree(EndToEndBenchmarkIT.summarize(rows));

		assertEquals(3, summary.at("/overall/questions").asInt());
		assertEquals(2, summary.at("/byQuestionEvidence/present/questions").asInt());
		assertEquals(50.0, summary.at("/byQuestionEvidence/present/ex").asDouble());
		assertEquals(100.0, summary.at("/byQuestionEvidence/absent/ex").asDouble());
		assertEquals(50.0, summary.at("/byTag/metric/ex").asDouble());
		assertEquals(1, summary.at("/failStages/recall").asInt());
	}

}
