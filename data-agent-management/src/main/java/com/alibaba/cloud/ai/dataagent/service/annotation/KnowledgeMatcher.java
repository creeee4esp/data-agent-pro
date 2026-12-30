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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 把绑定到数据源的业务知识匹配到表和列（schema annotation spec 4.5）。
 */
public final class KnowledgeMatcher {

	/** 每张表最多带几条业务知识 */
	static final int MAX_PER_TABLE = 10;

	/** 列级匹配的最低分数，达到后才算"业务知识"依据 */
	public static final int EVIDENCE_SCORE = 2;

	private KnowledgeMatcher() {
	}

	/** 一条业务知识和一张表的匹配结果 */
	public record Match(BusinessKnowledge knowledge, int score, Map<String, Integer> columnScores) {
	}

	/** 这张表匹配到的业务知识，按得分从高到低，最多 {@value #MAX_PER_TABLE} 条；得分为 0 的不返回。 */
	public static List<Match> match(TableInfoBO table, Map<String, ColumnProfile> profiles,
			List<BusinessKnowledge> knowledge) {
		List<Match> matches = new ArrayList<>();
		for (BusinessKnowledge item : knowledge) {
			Set<String> terms = terms(item);
			if (terms.isEmpty()) {
				continue;
			}
			String description = lower(item.getDescription());
			Map<String, Integer> columnScores = new HashMap<>();
			int tableScore = 0;
			if (contains(description, table.getName())) {
				tableScore = 2;
			}
			if (!AnnotationRules.commentMissing(table.getName(), table.getDescription())
					&& terms.stream().anyMatch(t -> lower(table.getDescription()).contains(t))) {
				tableScore = Math.max(tableScore, 3);
			}
			if (table.getColumns() != null) {
				for (ColumnInfoBO column : table.getColumns()) {
					int score = columnScore(column, profiles.getOrDefault(column.getName(), ColumnProfile.NONE), terms,
							description);
					if (score > 0) {
						columnScores.put(column.getName(), score);
					}
				}
			}
			int best = Math.max(tableScore, columnScores.values().stream().mapToInt(Integer::intValue).max().orElse(0));
			if (best > 0) {
				matches.add(new Match(item, best, columnScores));
			}
		}
		matches.sort(Comparator.comparingInt(Match::score)
			.reversed()
			.thenComparing(m -> String.valueOf(m.knowledge().getBusinessTerm())));
		return matches.size() > MAX_PER_TABLE ? new ArrayList<>(matches.subList(0, MAX_PER_TABLE)) : matches;
	}

	static int columnScore(ColumnInfoBO column, ColumnProfile profile, Set<String> terms, String description) {
		String comment = AnnotationRules.commentMissing(column.getName(), column.getDescription()) ? ""
				: lower(column.getDescription());
		// 业务名词或同义词和原注释、样本值完全一致：3 分
		for (String term : terms) {
			if (term.equals(comment) || profile.values().stream().anyMatch(v -> term.equals(lower(v)))) {
				return 3;
			}
		}
		int score = 0;
		// 业务名词或同义词出现在列名切词展开后的含义里，或者和原注释互相包含：2 分
		String meanings = meanings(column.getName());
		for (String term : terms) {
			if ((!meanings.isEmpty() && (meanings.contains(term) || term.contains(meanings)))
					|| (!comment.isEmpty() && (comment.contains(term) || term.contains(comment)))) {
				score = 2;
				break;
			}
		}
		// 说明里出现列名：2 分
		if (score == 0 && contains(description, column.getName())) {
			score = 2;
		}
		return score;
	}

	/** 业务名词和同义词，转小写，去掉少于 2 个字符的 */
	static Set<String> terms(BusinessKnowledge item) {
		Set<String> terms = new LinkedHashSet<>();
		addTerm(terms, item.getBusinessTerm());
		if (item.getSynonyms() != null) {
			for (String synonym : item.getSynonyms().split("[,，、;；\\s]+")) {
				addTerm(terms, synonym);
			}
		}
		return terms;
	}

	private static void addTerm(Set<String> terms, String term) {
		if (term != null && term.strip().length() >= 2) {
			terms.add(term.strip().toLowerCase(Locale.ROOT));
		}
	}

	/** 列名切词后缩写词典里的中文含义拼在一起，例如 pay_amt → "支付金额" */
	private static String meanings(String name) {
		StringBuilder text = new StringBuilder();
		for (String token : NameTokens.split(name)) {
			String meaning = NameTokens.meaning(token);
			if (meaning != null) {
				text.append(meaning.split("/")[0]);
			}
		}
		return text.toString();
	}

	/** 说明里是否出现这个名字（整个名字，忽略大小写；名字少于 3 个字符时不算） */
	private static boolean contains(String text, String name) {
		return name != null && name.length() >= 3 && !text.isEmpty() && text.contains(name.toLowerCase(Locale.ROOT));
	}

	private static String lower(String text) {
		return text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
	}

}
