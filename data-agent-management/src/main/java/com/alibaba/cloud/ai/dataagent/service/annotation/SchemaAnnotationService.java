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

import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotation;
import com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceMapper;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceTablesMapper;
import com.alibaba.cloud.ai.dataagent.mapper.SchemaAnnotationMapper;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaInitJobService;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * 补充注释的审核（schema annotation spec 6.3、7.1）：按表汇总、查看、采用 / 拒绝 / 修改、批量操作、库级推断、导出。改动后提交一次增量同步。
 */
@Slf4j
@Service
public class SchemaAnnotationService {

	public static final String ACCEPT = "ACCEPT";

	public static final String REJECT = "REJECT";

	public static final String EDIT = "EDIT";

	private final SchemaAnnotationMapper mapper;

	private final SchemaInitJobService schemaInitJobService;

	private final AgentDatasourceMapper agentDatasourceMapper;

	private final AgentDatasourceTablesMapper tablesMapper;

	public SchemaAnnotationService(SchemaAnnotationMapper mapper, SchemaInitJobService schemaInitJobService,
			AgentDatasourceMapper agentDatasourceMapper, AgentDatasourceTablesMapper tablesMapper) {
		this.mapper = mapper;
		this.schemaInitJobService = schemaInitJobService;
		this.agentDatasourceMapper = agentDatasourceMapper;
		this.tablesMapper = tablesMapper;
	}

	/** 一张表的汇总 */
	public record TableSummary(String tableName, int total, int pending, int accepted, int rejected, int stale,
			int high, int medium, int low, int priority) {
	}

	public record Page<T>(List<T> items, int total) {
	}

	/**
	 * 按表汇总，默认按"待审核且没把握"排序（待审核的低置信 3 分、中 2 分、高 1 分）。
	 * @param status 只看有这个状态注释的表；为空不过滤
	 * @param confidence 只看有这个置信度注释的表；为空不过滤
	 * @param keyword 表名包含的关键字
	 */
	public Page<TableSummary> tables(Integer datasourceId, String status, String confidence, String keyword, int page,
			int size) {
		Map<String, List<SchemaAnnotation>> byTable = new TreeMap<>();
		for (SchemaAnnotation annotation : mapper.selectByDatasource(datasourceId)) {
			if (!SchemaAnnotation.SCOPE_DATABASE.equals(annotation.getScope())) {
				byTable.computeIfAbsent(annotation.getTableName(), k -> new ArrayList<>()).add(annotation);
			}
		}
		List<TableSummary> summaries = new ArrayList<>();
		for (Map.Entry<String, List<SchemaAnnotation>> entry : byTable.entrySet()) {
			List<SchemaAnnotation> rows = entry.getValue();
			if (keyword != null && !keyword.isBlank()
					&& !entry.getKey().toLowerCase().contains(keyword.toLowerCase())) {
				continue;
			}
			if (status != null && !status.isBlank() && rows.stream().noneMatch(r -> status.equals(r.getStatus()))) {
				continue;
			}
			if (confidence != null && !confidence.isBlank()
					&& rows.stream().noneMatch(r -> confidence.equals(r.getConfidence()))) {
				continue;
			}
			summaries.add(summarize(entry.getKey(), rows));
		}
		summaries
			.sort(Comparator.comparingInt(TableSummary::priority).reversed().thenComparing(TableSummary::tableName));
		int from = Math.max(0, (page - 1) * size);
		int to = Math.min(summaries.size(), from + size);
		return new Page<>(from >= to ? List.of() : summaries.subList(from, to), summaries.size());
	}

	static TableSummary summarize(String table, List<SchemaAnnotation> rows) {
		int pending = 0;
		int accepted = 0;
		int rejected = 0;
		int stale = 0;
		int high = 0;
		int medium = 0;
		int low = 0;
		int priority = 0;
		for (SchemaAnnotation row : rows) {
			switch (row.getStatus()) {
				case SchemaAnnotation.STATUS_PENDING -> {
					pending++;
					priority += AnnotationRules.weight(row.getConfidence());
				}
				case SchemaAnnotation.STATUS_ACCEPTED -> accepted++;
				case SchemaAnnotation.STATUS_REJECTED -> rejected++;
				case SchemaAnnotation.STATUS_STALE -> stale++;
				default -> {
				}
			}
			if (AnnotationRules.HIGH.equals(row.getConfidence())) {
				high++;
			}
			else if (AnnotationRules.MEDIUM.equals(row.getConfidence())) {
				medium++;
			}
			else if (AnnotationRules.LOW.equals(row.getConfidence())) {
				low++;
			}
		}
		return new TableSummary(table, rows.size(), pending, accepted, rejected, stale, high, medium, low, priority);
	}

	/** 一张表的表级和列级注释：表级在前，列按列名排序 */
	public List<SchemaAnnotation> table(Integer datasourceId, String tableName) {
		List<SchemaAnnotation> rows = new ArrayList<>(mapper.selectByTable(datasourceId, tableName));
		rows.removeIf(r -> SchemaAnnotation.SCOPE_DATABASE.equals(r.getScope()));
		rows.sort(Comparator.comparing((SchemaAnnotation r) -> SchemaAnnotation.SCOPE_COLUMN.equals(r.getScope()))
			.thenComparing(SchemaAnnotation::getColumnName));
		return rows;
	}

	/** 采用、拒绝，或修改后采用（修改后来源变为人工编辑） */
	public SchemaAnnotation update(Integer datasourceId, Long id, String action, String description, String synonyms) {
		SchemaAnnotation row = mapper.selectById(id);
		if (row == null || !row.getDatasourceId().equals(datasourceId)
				|| SchemaAnnotation.SCOPE_DATABASE.equals(row.getScope())) {
			throw new IllegalArgumentException("注释不存在");
		}
		LocalDateTime now = LocalDateTime.now();
		switch (action) {
			case ACCEPT -> {
				if (SchemaAnnotation.STATUS_STALE.equals(row.getStatus())) {
					throw new IllegalArgumentException("表结构已变化，这条注释已过期，请重新生成或修改后采用");
				}
				mapper.updateStatus(id, SchemaAnnotation.STATUS_ACCEPTED, now);
			}
			case REJECT -> mapper.updateStatus(id, SchemaAnnotation.STATUS_REJECTED, now);
			case EDIT -> {
				if (description == null || description.isBlank()) {
					throw new IllegalArgumentException("描述不能为空");
				}
				SchemaAnnotation edited = row.toBuilder()
					.source(SchemaAnnotation.SOURCE_MANUAL)
					.description(description.strip())
					.synonyms(normalizeSynonyms(synonyms))
					.confidence(null)
					.status(SchemaAnnotation.STATUS_ACCEPTED)
					.updateTime(now)
					.build();
				if (SchemaAnnotation.STATUS_STALE.equals(row.getStatus())) {
					// 过期的注释修改后按当前结构生效：清空结构哈希，下次同步时记下当前结构的哈希
					edited.setStructureHash("");
				}
				mapper.updateContent(edited);
			}
			default -> throw new IllegalArgumentException("action 只能是 ACCEPT、REJECT 或 EDIT");
		}
		requestSync(datasourceId);
		return mapper.selectById(id);
	}

	/**
	 * 批量采用或拒绝待审核的注释。
	 * @param tableName 只处理这张表；为空处理整个数据源
	 * @param confidence 只处理这个置信度；为空不限
	 * @return 处理的条数
	 */
	public int batch(Integer datasourceId, String tableName, String confidence, String action) {
		String status = switch (action) {
			case ACCEPT -> SchemaAnnotation.STATUS_ACCEPTED;
			case REJECT -> SchemaAnnotation.STATUS_REJECTED;
			default -> throw new IllegalArgumentException("action 只能是 ACCEPT 或 REJECT");
		};
		List<Long> ids = mapper.selectByDatasource(datasourceId)
			.stream()
			.filter(r -> !SchemaAnnotation.SCOPE_DATABASE.equals(r.getScope()))
			.filter(r -> SchemaAnnotation.STATUS_PENDING.equals(r.getStatus()))
			.filter(r -> tableName == null || tableName.isBlank() || tableName.equals(r.getTableName()))
			.filter(r -> confidence == null || confidence.isBlank() || confidence.equals(r.getConfidence()))
			.map(SchemaAnnotation::getId)
			.toList();
		LocalDateTime now = LocalDateTime.now();
		for (int from = 0; from < ids.size(); from += 500) {
			mapper.updateStatusByIds(ids.subList(from, Math.min(ids.size(), from + 500)), status, now);
		}
		if (!ids.isEmpty()) {
			requestSync(datasourceId);
		}
		return ids.size();
	}

	/** 库级推断；没有时为 null */
	public SchemaAnnotation database(Integer datasourceId) {
		return mapper.selectOne(datasourceId, SchemaAnnotation.SCOPE_DATABASE, "", "");
	}

	/** 修改库级推断（JSON：domain、conventions、abbreviations），之后生成时直接用它 */
	public SchemaAnnotation updateDatabase(Integer datasourceId, AnnotationOutput.DatabaseResult value) {
		String json;
		try {
			json = JsonUtil.getObjectMapper().writeValueAsString(value);
		}
		catch (JsonProcessingException e) {
			throw new IllegalArgumentException("库级推断格式不正确", e);
		}
		LocalDateTime now = LocalDateTime.now();
		SchemaAnnotation current = database(datasourceId);
		if (current == null) {
			mapper.insert(SchemaAnnotation.builder()
				.datasourceId(datasourceId)
				.scope(SchemaAnnotation.SCOPE_DATABASE)
				.tableName("")
				.columnName("")
				.source(SchemaAnnotation.SOURCE_MANUAL)
				.description(json)
				.status(SchemaAnnotation.STATUS_ACCEPTED)
				.structureHash("")
				.createTime(now)
				.updateTime(now)
				.build());
		}
		else {
			mapper.updateContent(current.toBuilder()
				.source(SchemaAnnotation.SOURCE_MANUAL)
				.description(json)
				.status(SchemaAnnotation.STATUS_ACCEPTED)
				.updateTime(now)
				.build());
		}
		return database(datasourceId);
	}

	/** 导出 CSV（评估用，spec 第 8 节）：表、列、原注释、候选描述、同义词、置信度、依据、状态、来源 */
	public String exportCsv(Integer datasourceId) {
		StringBuilder csv = new StringBuilder("\uFEFF表,列,原注释,候选描述,同义词,用途,置信度,依据,状态,来源\n");
		mapper.selectByDatasource(datasourceId)
			.stream()
			.filter(r -> !SchemaAnnotation.SCOPE_DATABASE.equals(r.getScope()))
			.sorted(Comparator.comparing(SchemaAnnotation::getTableName).thenComparing(SchemaAnnotation::getColumnName))
			.forEach(r -> csv.append(cells(r.getTableName(), r.getColumnName(), r.getOriginalComment(),
					r.getDescription(), r.getSynonyms(), r.getRole(), r.getConfidence(),
					String.join("；", AnnotationPipeline.parseList(r.getEvidence())), r.getStatus(), r.getSource())));
		return csv.toString();
	}

	private static String cells(String... values) {
		return java.util.Arrays.stream(values)
			.map(v -> v == null ? "" : '"' + v.replace("\"", "\"\"").replace("\r", " ").replace("\n", " ") + '"')
			.collect(Collectors.joining(",")) + "\n";
	}

	private static String normalizeSynonyms(String synonyms) {
		if (synonyms == null || synonyms.isBlank()) {
			return null;
		}
		String value = java.util.Arrays.stream(synonyms.split("[,，、;；]+"))
			.map(String::strip)
			.filter(s -> !s.isEmpty())
			.distinct()
			.limit(AnnotationGenerator.MAX_SYNONYMS)
			.collect(Collectors.joining(","));
		return value.isEmpty() ? null : value;
	}

	/** 审核改动后提交一次增量同步，让注释进入向量文本（spec 6.3）。没有智能体或没选表时跳过。 */
	void requestSync(Integer datasourceId) {
		try {
			Long agentId = agentDatasourceMapper.selectAnyAgentIdByDatasourceId(datasourceId);
			List<String> tables = tablesMapper.getSelectedTablesByDatasourceId(datasourceId);
			if (agentId == null || tables.isEmpty()) {
				return;
			}
			schemaInitJobService.submit(agentId, datasourceId, tables, SchemaInitJobStatus.Trigger.ANNOTATION,
					SchemaInitJobStatus.Mode.INCREMENTAL);
		}
		catch (RuntimeException e) {
			log.warn("Failed to submit schema sync after annotation change on datasource {}: {}", datasourceId,
					Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
		}
	}

}
