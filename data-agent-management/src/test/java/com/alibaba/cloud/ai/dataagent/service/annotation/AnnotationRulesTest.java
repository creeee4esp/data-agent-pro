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
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 名字预处理、画像、原注释质量、置信度、业务知识匹配（schema annotation spec 3、4.1、4.2、4.5、4.8） */
class AnnotationRulesTest {

	@Test
	void namesAreSplitAndAbbreviationsExpanded() {
		assertThat(NameTokens.split("payAmt2_cst-ID")).containsExactly("pay", "amt", "2", "cst", "id");
		assertThat(NameTokens.hint("pay_amt")).isEqualTo("pay（支付） / amt（金额）");
		assertThat(NameTokens.readable("order_amount")).isTrue();
		assertThat(NameTokens.readable("cst_id")).isTrue();
		assertThat(NameTokens.readable("f_xq")).isFalse();
		assertThat(NameTokens.readable("c1")).isFalse();
		assertThat(NameTokens.tableConventions("dwd_trade_pay_di")).containsExactly("dwd_ 前缀：明细层", "_di 后缀：每日增量");
		assertThat(NameTokens.tableCoreTokens("dws_trade_user_1d")).containsExactly("trade", "user");
	}

	@Test
	void profileDetectsFormatsAndEnums() {
		assertThat(ColumnProfile.of(List.of("13812345678", "13900001111")).format())
			.isEqualTo(ColumnProfile.Format.PHONE);
		assertThat(ColumnProfile.of(List.of("2026-12-30", "2026-01-05")).format()).isEqualTo(ColumnProfile.Format.DATE);
		assertThat(ColumnProfile.of(List.of("2026-12-30 10:00:01")).format()).isEqualTo(ColumnProfile.Format.DATETIME);
		assertThat(ColumnProfile.of(List.of("1767052800", "1767139200")).format())
			.isEqualTo(ColumnProfile.Format.TIMESTAMP);
		assertThat(ColumnProfile.of(List.of("12.50", "199")).format()).isEqualTo(ColumnProfile.Format.DECIMAL);
		assertThat(ColumnProfile.of(List.of("张三", "李四")).format()).isEqualTo(ColumnProfile.Format.TEXT);

		List<String> status = new ArrayList<>();
		status.addAll(Collections.nCopies(15, "0"));
		status.addAll(Collections.nCopies(4, "1"));
		status.add(null);
		ColumnProfile profile = ColumnProfile.of(status);
		assertThat(profile.enumLike()).isTrue();
		assertThat(profile.enumDistribution()).containsEntry("0", 0.789);
		assertThat(profile.nullRate()).isEqualTo(0.05);
		assertThat(profile.min()).isEqualTo("0");
		assertThat(profile.describe()).contains("疑似枚举 {0:79%, 1:21%}");
		assertThat(profile.describe(false)).doesNotContain("0:79%").contains("疑似枚举（2 个取值）");
		assertThat(ColumnProfile.of(List.of()).sampledRows()).isZero();
	}

	@Test
	void uselessCommentsCountAsMissing() {
		assertThat(AnnotationRules.commentMissing("pay_amt", null)).isTrue();
		assertThat(AnnotationRules.commentMissing("pay_amt", " ")).isTrue();
		assertThat(AnnotationRules.commentMissing("pay_amt", "PAY_AMT")).isTrue();
		assertThat(AnnotationRules.commentMissing("pay_amt", "payamt")).isTrue();
		assertThat(AnnotationRules.commentMissing("c1", "字段1")).isTrue();
		assertThat(AnnotationRules.commentMissing("c1", "备用字段")).isTrue();
		assertThat(AnnotationRules.commentMissing("c1", "123")).isTrue();
		assertThat(AnnotationRules.commentMissing("pay_amt", "实付金额")).isFalse();
	}

	@Test
	void confidenceFollowsTheEvidenceCount() {
		assertThat(AnnotationRules.confidence(new AnnotationRules.Evidence(true, true, false, false, false)))
			.isEqualTo("HIGH");
		assertThat(AnnotationRules.confidence(new AnnotationRules.Evidence(true, false, false, false, false)))
			.isEqualTo("MEDIUM");
		assertThat(AnnotationRules.confidence(new AnnotationRules.Evidence(false, false, false, true, false)))
			.isEqualTo("MEDIUM");
		assertThat(AnnotationRules.confidence(new AnnotationRules.Evidence(false, false, false, false, false)))
			.isEqualTo("LOW");
		assertThat(AnnotationRules.confidence(new AnnotationRules.Evidence(true, true, true, false, true)))
			.isEqualTo("LOW");
	}

	@Test
	void contradictionsBetweenRoleAndFormat() {
		ColumnProfile dates = ColumnProfile.of(List.of("2026-12-30"));
		ColumnProfile amounts = ColumnProfile.of(List.of("12.50"));
		assertThat(AnnotationRules.contradicts(dates, "MEASURE", "金额")).isTrue();
		assertThat(AnnotationRules.contradicts(amounts, "MEASURE", "金额")).isFalse();
		assertThat(AnnotationRules.contradicts(amounts, "TIME", "下单时间")).isTrue();
		assertThat(AnnotationRules.contradicts(amounts, "MEASURE", "推测为金额")).isTrue();
		assertThat(AnnotationRules.contradicts(ColumnProfile.NONE, "MEASURE", "金额")).isFalse();
		assertThat(AnnotationRules.sampleSupports(amounts, "MEASURE")).isTrue();
		assertThat(AnnotationRules.sampleSupports(dates, "TIME")).isTrue();
		assertThat(AnnotationRules.sampleSupports(ColumnProfile.of(List.of("张三")), "ATTRIBUTE")).isFalse();
	}

	@Test
	void structureHashChangesWithTypeOrComment() {
		ColumnInfoBO column = ColumnInfoBO.builder().name("amt").type("DECIMAL").build();
		String hash = AnnotationRules.columnHash("orders", column);
		assertThat(AnnotationRules.columnHash("orders", column)).isEqualTo(hash);
		column.setType("BIGINT");
		assertThat(AnnotationRules.columnHash("orders", column)).isNotEqualTo(hash);

		TableInfoBO table = TableInfoBO.builder().name("orders").columns(new ArrayList<>(List.of(column))).build();
		String tableHash = AnnotationRules.tableHash(table);
		table.getColumns().add(ColumnInfoBO.builder().name("status").type("INT").build());
		assertThat(AnnotationRules.tableHash(table)).isNotEqualTo(tableHash);
	}

	@Test
	void businessKnowledgeIsMatchedToColumns() {
		ColumnInfoBO payAmt = ColumnInfoBO.builder().name("pay_amt").type("DECIMAL").build();
		ColumnInfoBO channel = ColumnInfoBO.builder().name("chnl").type("VARCHAR").build();
		ColumnInfoBO other = ColumnInfoBO.builder().name("x1").type("INT").build();
		TableInfoBO table = TableInfoBO.builder().name("trade_pay").columns(List.of(payAmt, channel, other)).build();
		Map<String, ColumnProfile> profiles = Map.of("chnl", ColumnProfile.of(List.of("支付宝", "微信")));
		BusinessKnowledge amount = BusinessKnowledge.builder().businessTerm("支付金额").description("用户实际支付").build();
		BusinessKnowledge alipay = BusinessKnowledge.builder()
			.businessTerm("支付渠道")
			.synonyms("支付宝,微信")
			.description("trade_pay 表的 chnl 字段")
			.build();
		BusinessKnowledge unrelated = BusinessKnowledge.builder().businessTerm("库存周转").description("无关").build();

		List<KnowledgeMatcher.Match> matches = KnowledgeMatcher.match(table, profiles,
				List.of(amount, alipay, unrelated));

		assertThat(matches).extracting(m -> m.knowledge().getBusinessTerm()).containsExactly("支付渠道", "支付金额");
		assertThat(matches.get(0).columnScores()).containsEntry("chnl", 3);
		assertThat(matches.get(1).columnScores()).containsEntry("pay_amt", 2).doesNotContainKey("x1");
	}

}
