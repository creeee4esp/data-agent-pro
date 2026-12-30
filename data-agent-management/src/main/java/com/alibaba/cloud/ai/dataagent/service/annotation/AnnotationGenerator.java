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
import com.alibaba.cloud.ai.dataagent.prompt.PromptLoader;
import com.alibaba.cloud.ai.dataagent.service.llm.LlmService;
import com.alibaba.cloud.ai.dataagent.util.JsonParseUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 调用模型生成注释（schema annotation spec 4.3、4.5 ~ 4.7）：组装提示词、宽表分批、解析和校验输出。置信度由调用方按规则计算。
 */
@Slf4j
@Component
public class AnnotationGenerator {

	static final String USER_MARKER = "=== 用户输入 ===";

	static final int MAX_DESCRIPTION = 60;

	static final int MAX_SYNONYMS = 5;

	/** 库级推断最多带的表名数 */
	static final int MAX_DATABASE_TABLES = 2000;

	static final int MAX_DATABASE_TERMS = 200;

	static final Duration CALL_TIMEOUT = Duration.ofMinutes(3);

	private final LlmService llmService;

	private final JsonParseUtil jsonParseUtil;

	public AnnotationGenerator(LlmService llmService, JsonParseUtil jsonParseUtil) {
		this.llmService = llmService;
		this.jsonParseUtil = jsonParseUtil;
	}

	/**
	 * 一张表的上下文（spec 4.5）。
	 *
	 * @param table 表（评估模式下原注释已清空）
	 * @param profiles 列名 → 画像
	 * @param database 库级推断的文字
	 * @param relations 关联的描述，每条一行
	 * @param sameName 同名列已生成的描述，每条一行
	 * @param knowledge 匹配到的业务知识
	 * @param columnsPerCall 宽表每批列数
	 * @param sendSamples 是否带样本值（关闭时只带统计）
	 */
	public record TableContext(TableInfoBO table, Map<String, ColumnProfile> profiles, String database,
			List<String> relations, List<String> sameName, List<KnowledgeMatcher.Match> knowledge, int columnsPerCall,
			boolean sendSamples) {
	}

	/** 生成一张表的注释：返回校验后的结果，缺失的列不在 columns 里。 */
	public AnnotationOutput.TableResult generate(TableContext context) {
		List<ColumnInfoBO> columns = Objects.requireNonNullElse(context.table().getColumns(), List.of());
		int batchSize = Math.max(1, context.columnsPerCall());
		AnnotationOutput.TableResult merged = new AnnotationOutput.TableResult();
		if (columns.isEmpty()) {
			AnnotationOutput.TableResult only = callWithRetry(context, List.of(), true);
			merged.setTable(only.getTable());
			return merged;
		}
		for (int from = 0; from < columns.size(); from += batchSize) {
			List<ColumnInfoBO> batch = columns.subList(from, Math.min(columns.size(), from + batchSize));
			AnnotationOutput.TableResult result = callWithRetry(context, batch, from == 0);
			if (from == 0) {
				merged.setTable(result.getTable());
			}
			merged.getColumns().addAll(result.getColumns());
		}
		return merged;
	}

	/** 解析失败时重试一次；两次都失败时抛出异常（这张表记为失败）。 */
	private AnnotationOutput.TableResult callWithRetry(TableContext context, List<ColumnInfoBO> batch,
			boolean withTable) {
		String[] prompt = tablePrompt(context, batch, withTable);
		RuntimeException last = null;
		for (int attempt = 0; attempt < 2; attempt++) {
			try {
				AnnotationOutput.TableResult result = parse(call(prompt[0], prompt[1]),
						AnnotationOutput.TableResult.class);
				return validate(result, batch, withTable);
			}
			catch (RuntimeException e) {
				last = e;
				log.warn("Annotation generation for table {} failed (attempt {}): {}", context.table().getName(),
						attempt + 1, e.getMessage());
			}
		}
		throw last;
	}

	/** 库级推断（spec 4.3）。失败时返回 null，任务继续。 */
	public AnnotationOutput.DatabaseResult inferDatabase(List<String> tableNames, List<TableInfoBO> coreTables,
			List<String> terms) {
		List<String> names = sampleEvenly(tableNames, MAX_DATABASE_TABLES);
		StringBuilder core = new StringBuilder();
		for (TableInfoBO table : coreTables) {
			core.append(table.getName())
				.append(": ")
				.append(Objects.requireNonNullElse(table.getColumns(), List.<ColumnInfoBO>of())
					.stream()
					.map(ColumnInfoBO::getName)
					.collect(Collectors.joining(", ")))
				.append('\n');
		}
		Map<String, String> values = new LinkedHashMap<>();
		values.put("table_count", String.valueOf(tableNames.size()));
		values.put("sampled_note", names.size() < tableNames.size() ? "，均匀抽取 " + names.size() + " 张" : "");
		values.put("table_names", String.join("\n", names));
		values.put("core_tables", core.isEmpty() ? "无" : core.toString().strip());
		values.put("terms",
				terms.isEmpty() ? "无" : String.join("、", terms.subList(0, Math.min(terms.size(), MAX_DATABASE_TERMS))));
		String[] prompt = split(fill(PromptLoader.loadPrompt("schema-annotation-database"), values));
		try {
			return parse(call(prompt[0], prompt[1]), AnnotationOutput.DatabaseResult.class);
		}
		catch (RuntimeException e) {
			log.warn("Database-level inference failed: {}", e.getMessage());
			return null;
		}
	}

	String[] tablePrompt(TableContext context, List<ColumnInfoBO> batch, boolean withTable) {
		TableInfoBO table = context.table();
		List<String> hints = new ArrayList<>();
		hints.add(NameTokens.hint(table.getName()));
		hints.addAll(NameTokens.tableConventions(table.getName()));
		StringBuilder columns = new StringBuilder();
		int index = 1;
		for (ColumnInfoBO column : batch) {
			ColumnProfile profile = context.profiles().getOrDefault(column.getName(), ColumnProfile.NONE);
			columns.append(index++)
				.append(". ")
				.append(column.getName())
				.append(" | 类型 ")
				.append(Objects.toString(column.getType(), "未知"))
				.append(column.isPrimary() ? " | 主键" : "")
				.append(column.isNotnull() ? " | 非空" : "")
				.append(" | 名字提示 ")
				.append(NameTokens.hint(column.getName()))
				.append(" | 原注释 ")
				.append(AnnotationRules.commentMissing(column.getName(), column.getDescription()) ? "无"
						: column.getDescription())
				.append(" | ")
				.append(profile.describe(context.sendSamples()))
				.append('\n');
		}
		StringBuilder knowledge = new StringBuilder();
		for (KnowledgeMatcher.Match match : context.knowledge()) {
			knowledge.append("- ")
				.append(match.knowledge().getBusinessTerm())
				.append("：")
				.append(Objects.toString(match.knowledge().getDescription(), ""));
			if (match.knowledge().getSynonyms() != null && !match.knowledge().getSynonyms().isBlank()) {
				knowledge.append("（同义词：").append(match.knowledge().getSynonyms()).append("）");
			}
			knowledge.append('\n');
		}
		Map<String, String> values = new LinkedHashMap<>();
		values.put("table_instruction", withTable ? "" : "\n本次只生成列，table 字段输出 null。");
		values.put("database", context.database() == null || context.database().isBlank() ? "未知" : context.database());
		values.put("table_name", table.getName());
		values.put("table_hint", String.join("；", hints));
		values.put("table_comment",
				AnnotationRules.commentMissing(table.getName(), table.getDescription()) ? "无" : table.getDescription());
		values.put("sampled_rows", String
			.valueOf(context.profiles().values().stream().mapToInt(ColumnProfile::sampledRows).max().orElse(0)));
		values.put("columns", columns.isEmpty() ? "（这张表没有列）" : columns.toString().strip());
		values.put("relations", context.relations().isEmpty() ? "无" : String.join("\n", context.relations()));
		values.put("same_name", context.sameName().isEmpty() ? "无" : String.join("\n", context.sameName()));
		values.put("knowledge", knowledge.isEmpty() ? "无" : knowledge.toString().strip());
		return split(fill(PromptLoader.loadPrompt("schema-annotation"), values));
	}

	/**
	 * 校验（spec 4.7）：列必须和输入一一对应，多出的、名字不匹配的丢弃，缺的不放进结果；描述超长截断；同义词去重、去掉和列名相同的。
	 */
	static AnnotationOutput.TableResult validate(AnnotationOutput.TableResult result, List<ColumnInfoBO> batch,
			boolean withTable) {
		if (result == null) {
			throw new IllegalStateException("模型没有返回结果");
		}
		AnnotationOutput.TableResult clean = new AnnotationOutput.TableResult();
		if (withTable && result.getTable() != null && result.getTable().getDescription() != null
				&& !result.getTable().getDescription().isBlank()) {
			AnnotationOutput.TablePart table = result.getTable();
			table.setDescription(truncate(table.getDescription().strip(), MAX_DESCRIPTION * 2));
			table.setSynonyms(cleanSynonyms(table.getSynonyms(), null));
			table.setEvidence(cleanList(table.getEvidence()));
			clean.setTable(table);
		}
		Map<String, ColumnInfoBO> wanted = new HashMap<>();
		for (ColumnInfoBO column : batch) {
			wanted.put(column.getName(), column);
		}
		Set<String> seen = new LinkedHashSet<>();
		for (AnnotationOutput.ColumnPart part : Objects.requireNonNullElse(result.getColumns(),
				List.<AnnotationOutput.ColumnPart>of())) {
			if (part == null || part.getName() == null || !wanted.containsKey(part.getName())
					|| !seen.add(part.getName()) || part.getDescription() == null || part.getDescription().isBlank()) {
				continue;
			}
			part.setDescription(truncate(part.getDescription().strip(), MAX_DESCRIPTION));
			part.setRole(normalizeRole(part.getRole()));
			part.setSynonyms(cleanSynonyms(part.getSynonyms(), part.getName()));
			part.setEvidence(cleanList(part.getEvidence()));
			clean.getColumns().add(part);
		}
		if (!batch.isEmpty() && clean.getColumns().isEmpty()) {
			throw new IllegalStateException("模型输出的列和输入的列对不上");
		}
		return clean;
	}

	private static final Set<String> ROLES = Set.of("PRIMARY_KEY", "FOREIGN_KEY", "DIMENSION", "MEASURE", "TIME",
			"ATTRIBUTE");

	private static String normalizeRole(String role) {
		if (role == null) {
			return null;
		}
		String upper = role.strip().toUpperCase(Locale.ROOT);
		return ROLES.contains(upper) ? upper : null;
	}

	private static List<String> cleanSynonyms(List<String> synonyms, String name) {
		Set<String> result = new LinkedHashSet<>();
		for (String synonym : Objects.requireNonNullElse(synonyms, List.<String>of())) {
			if (synonym == null || synonym.isBlank() || synonym.strip().equalsIgnoreCase(name)) {
				continue;
			}
			result.add(truncate(synonym.strip().replace(",", "，"), 30));
			if (result.size() >= MAX_SYNONYMS) {
				break;
			}
		}
		return new ArrayList<>(result);
	}

	private static List<String> cleanList(List<String> items) {
		List<String> result = new ArrayList<>();
		for (String item : Objects.requireNonNullElse(items, List.<String>of())) {
			if (item != null && !item.isBlank()) {
				result.add(truncate(item.strip(), 200));
			}
		}
		return result;
	}

	private static String truncate(String text, int max) {
		return text.length() <= max ? text : text.substring(0, max);
	}

	String call(String system, String user) {
		String text = llmService.toStringFlux(llmService.call(system, user))
			.collect(Collectors.joining())
			.block(CALL_TIMEOUT);
		if (text == null || text.isBlank()) {
			throw new IllegalStateException("模型返回为空");
		}
		return text;
	}

	private <T> T parse(String text, Class<T> type) {
		String json = stripFence(text);
		try {
			T value = jsonParseUtil.tryConvertToObject(json, type);
			if (value == null) {
				throw new IllegalStateException("无法解析模型输出");
			}
			return value;
		}
		catch (RuntimeException e) {
			throw new IllegalStateException("无法解析模型输出：" + e.getMessage(), e);
		}
	}

	/** 去掉 ```json 代码块和前后多余的文字，只保留第一个 { 到最后一个 } */
	static String stripFence(String text) {
		String s = text.strip();
		int think = s.lastIndexOf("</think>");
		if (think >= 0) {
			s = s.substring(think + "</think>".length()).strip();
		}
		int start = s.indexOf('{');
		int end = s.lastIndexOf('}');
		return start >= 0 && end > start ? s.substring(start, end + 1) : s;
	}

	static String fill(String template, Map<String, String> values) {
		String text = template;
		for (Map.Entry<String, String> entry : values.entrySet()) {
			text = text.replace("{" + entry.getKey() + "}", entry.getValue());
		}
		return text;
	}

	static String[] split(String prompt) {
		int at = prompt.indexOf(USER_MARKER);
		if (at < 0) {
			return new String[] { "", prompt };
		}
		return new String[] { prompt.substring(0, at).strip(), prompt.substring(at + USER_MARKER.length()).strip() };
	}

	/** 按顺序均匀抽取最多 max 个 */
	static List<String> sampleEvenly(List<String> items, int max) {
		if (items.size() <= max) {
			return items;
		}
		List<String> result = new ArrayList<>(max);
		double step = (double) items.size() / max;
		for (int i = 0; i < max; i++) {
			result.add(items.get((int) (i * step)));
		}
		return result;
	}

}
