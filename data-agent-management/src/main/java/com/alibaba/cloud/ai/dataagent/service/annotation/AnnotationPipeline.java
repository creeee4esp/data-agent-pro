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

import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ResultSetBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.connector.DbQueryParameter;
import com.alibaba.cloud.ai.dataagent.connector.accessor.Accessor;
import com.alibaba.cloud.ai.dataagent.connector.accessor.AccessorFactory;
import com.alibaba.cloud.ai.dataagent.entity.BusinessKnowledge;
import com.alibaba.cloud.ai.dataagent.entity.Datasource;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotation;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotationJob;
import com.alibaba.cloud.ai.dataagent.mapper.AgentDatasourceTablesMapper;
import com.alibaba.cloud.ai.dataagent.mapper.BusinessKnowledgeMapper;
import com.alibaba.cloud.ai.dataagent.mapper.SchemaAnnotationMapper;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.datasource.DatasourceService;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaServiceImpl;
import com.alibaba.cloud.ai.dataagent.service.schema.TableMetadataService;
import com.alibaba.cloud.ai.dataagent.service.schemalink.graph.SchemaEdge;
import com.alibaba.cloud.ai.dataagent.service.schemalink.graph.SchemaGraph;
import com.alibaba.cloud.ai.dataagent.service.schemalink.graph.SchemaGraphBuilder;
import com.alibaba.cloud.ai.dataagent.service.schemalink.index.TableFamilyClassifier;
import com.alibaba.cloud.ai.dataagent.util.DocumentConverterUtil;
import com.alibaba.cloud.ai.dataagent.util.JsonUtil;
import com.alibaba.cloud.ai.dataagent.util.SqlUtil;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 一次注释生成任务的执行（docs/specs/2026-12-30-schema-annotation-spec.md 第 4
 * 节）：读结构、抽样画像、库级推断、按关联顺序逐表生成、跨表统一，写入 schema_annotation。
 */
@Slf4j
@Component
public class AnnotationPipeline {

	static final int COLUMN_READ_BATCH = 500;

	/** 库级推断带的核心表数 */
	static final int CORE_TABLES = 20;

	/** 同名列的已有描述最多带几条 */
	static final int MAX_SAME_NAME = 3;

	/** 跨表统一要求的取值重合度 */
	static final double UNIFY_OVERLAP = 0.5;

	private final DatasourceService datasourceService;

	private final AccessorFactory accessorFactory;

	private final TableMetadataService tableMetadataService;

	private final AgentDatasourceTablesMapper tablesMapper;

	private final BusinessKnowledgeMapper businessKnowledgeMapper;

	private final SchemaAnnotationMapper annotationMapper;

	private final AnnotationGenerator generator;

	private final DataAgentProperties.Annotation config;

	public AnnotationPipeline(DatasourceService datasourceService, AccessorFactory accessorFactory,
			TableMetadataService tableMetadataService, AgentDatasourceTablesMapper tablesMapper,
			BusinessKnowledgeMapper businessKnowledgeMapper, SchemaAnnotationMapper annotationMapper,
			AnnotationGenerator generator, DataAgentProperties properties) {
		this.datasourceService = datasourceService;
		this.accessorFactory = accessorFactory;
		this.tableMetadataService = tableMetadataService;
		this.tablesMapper = tablesMapper;
		this.businessKnowledgeMapper = businessKnowledgeMapper;
		this.annotationMapper = annotationMapper;
		this.generator = generator;
		this.config = properties.getAnnotation();
	}

	/** 任务进度，执行线程更新，心跳写库 */
	public static final class Progress {

		public volatile String phase = "PROFILING";

		public final AtomicInteger tableTotal = new AtomicInteger();

		public final AtomicInteger tableDone = new AtomicInteger();

		public final AtomicInteger tablesFailed = new AtomicInteger();

		public final AtomicInteger written = new AtomicInteger();

		/** 失败的表 → 原因（最多 100 条） */
		public final Map<String, String> failures = new ConcurrentHashMap<>();

	}

	/** 执行一次生成任务；结构读取失败等整体错误抛出异常，单张表失败记入 {@code progress.failures}。 */
	public void run(SchemaAnnotationJob job, Progress progress) throws Exception {
		Integer datasourceId = job.getDatasourceId();
		Datasource datasource = datasourceService.getDatasourceById(datasourceId);
		if (datasource == null) {
			throw new IllegalStateException("数据源不存在：" + datasourceId);
		}
		DbConfigBO dbConfig = datasourceService.getDbConfig(datasource);
		List<String> selected = tablesMapper.getSelectedTablesByDatasourceId(datasourceId);
		if (selected.isEmpty()) {
			throw new IllegalStateException("这个数据源没有被任何智能体选中的表");
		}
		boolean hide = Boolean.TRUE.equals(job.getHideComments());

		// 1. 读结构（全部选中的表：家族、关联、库级推断都要看全部）
		Accessor accessor = accessorFactory.getAccessorByDbConfig(dbConfig);
		DbQueryParameter dqp = DbQueryParameter.from(dbConfig).setSchema(dbConfig.getSchema()).setTables(selected);
		Map<String, List<String>> foreignKeyMap = SchemaServiceImpl
			.buildForeignKeyMap(accessor.showForeignKeys(dbConfig, dqp));
		List<TableInfoBO> tables = accessor.fetchTables(dbConfig, dqp);
		if (tables.isEmpty()) {
			throw new IllegalStateException("没有读到任何选中的表");
		}
		Map<String, List<ColumnInfoBO>> columnsByTable = new HashMap<>();
		List<String> names = tables.stream().map(TableInfoBO::getName).toList();
		for (int from = 0; from < names.size(); from += COLUMN_READ_BATCH) {
			DbQueryParameter param = DbQueryParameter.from(dbConfig)
				.setSchema(dbConfig.getSchema())
				.setTables(new ArrayList<>(names.subList(from, Math.min(names.size(), from + COLUMN_READ_BATCH))));
			columnsByTable.putAll(accessor.showColumnsOfTables(dbConfig, param));
		}
		tableMetadataService.applyStructure(tables, columnsByTable, foreignKeyMap);
		Map<String, TableInfoBO> byName = new LinkedHashMap<>();
		for (TableInfoBO table : tables) {
			byName.put(table.getName(), table);
		}

		// 2. 家族和关联图
		Map<String, String> families = TableFamilyClassifier.classify(tables);
		List<SchemaEdge> edges = graph(datasourceId, tables).getEdges();
		Map<String, Integer> inDegree = new HashMap<>();
		Map<String, List<SchemaEdge>> edgesByTable = new HashMap<>();
		for (SchemaEdge edge : edges) {
			inDegree.merge(edge.getToTable(), 1, Integer::sum);
			edgesByTable.computeIfAbsent(edge.getFromTable(), k -> new ArrayList<>()).add(edge);
			edgesByTable.computeIfAbsent(edge.getToTable(), k -> new ArrayList<>()).add(edge);
		}

		// 3. 要生成的表：范围内的代表表；和代表表列不一致的家族成员单独生成，其余成员继承
		Set<String> inScope = scope(job, byName.keySet());
		Map<String, SchemaAnnotation> existing = new HashMap<>();
		for (SchemaAnnotation annotation : annotationMapper.selectByDatasource(datasourceId)) {
			existing.put(AnnotationOverlay.key(annotation.getTableName(), annotation.getColumnName()) + "\u0000"
					+ annotation.getScope(), annotation);
		}
		List<String> targets = new ArrayList<>();
		Map<String, List<String>> inheritors = new HashMap<>();
		for (String name : inScope) {
			String representative = families.getOrDefault(name, name);
			boolean inherits = !representative.equals(name) && byName.containsKey(representative)
					&& columnNames(byName.get(representative)).containsAll(columnNames(byName.get(name)));
			if (inherits) {
				inheritors.computeIfAbsent(representative, k -> new ArrayList<>()).add(name);
				if (!inScope.contains(representative)) {
					targets.add(representative);
				}
			}
			else {
				targets.add(name);
			}
		}
		targets = targets.stream()
			.distinct()
			.filter(name -> needsWork(job, byName.get(name), hide) || inheritors.getOrDefault(name, List.of())
				.stream()
				.anyMatch(m -> needsWork(job, byName.get(m), hide)))
			.sorted(Comparator.comparingInt((String t) -> inDegree.getOrDefault(t, 0))
				.reversed()
				.thenComparing(Comparator.naturalOrder()))
			.collect(Collectors.toCollection(ArrayList::new));
		progress.tableTotal.set(targets.size());
		log.info("Annotation job {}: {} tables in scope, {} to generate", job.getId(), inScope.size(), targets.size());
		if (targets.isEmpty()) {
			return;
		}

		// 4. 抽样画像
		progress.phase = "PROFILING";
		Map<String, Map<String, ColumnProfile>> profiles = new ConcurrentHashMap<>();
		for (String name : targets) {
			profiles.put(name, profile(accessor, dbConfig, byName.get(name)));
			progress.tableDone.incrementAndGet();
		}

		// 5. 库级推断：人工修改过的直接用
		progress.phase = "INFERRING";
		List<BusinessKnowledge> knowledge = knowledge(datasourceId);
		String database = databaseSummary(job, tables, inDegree, knowledge, existing);

		// 6. 逐表生成
		progress.phase = "GENERATING";
		progress.tableDone.set(0);
		Map<String, String> tableDescriptions = new ConcurrentHashMap<>();
		Map<String, List<String>> sameName = new ConcurrentHashMap<>();
		Map<String, AnnotationOutput.TableResult> results = new ConcurrentHashMap<>();
		ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, config.getConcurrency()));
		try {
			List<Future<?>> futures = new ArrayList<>();
			for (String name : targets) {
				futures.add(pool.submit(() -> {
					try {
						TableInfoBO table = hide ? hideComments(byName.get(name)) : byName.get(name);
						AnnotationGenerator.TableContext context = new AnnotationGenerator.TableContext(table,
								profiles.get(name), database, relations(name, edgesByTable, tableDescriptions),
								sameNameHints(table, sameName),
								KnowledgeMatcher.match(table, profiles.get(name), knowledge),
								config.getColumnsPerCall(), config.isSendSamples());
						AnnotationOutput.TableResult result = generator.generate(context);
						results.put(name, result);
						if (result.getTable() != null) {
							tableDescriptions.put(name, result.getTable().getDescription());
						}
						for (AnnotationOutput.ColumnPart column : result.getColumns()) {
							sameName
								.computeIfAbsent(column.getName().toLowerCase(Locale.ROOT),
										k -> java.util.Collections.synchronizedList(new ArrayList<>()))
								.add(name + "." + column.getName() + "：" + column.getDescription());
						}
						save(job, byName.get(name), name, result, context, edgesByTable, existing, progress, hide,
								null);
						for (String member : inheritors.getOrDefault(name, List.of())) {
							if (inScope.contains(member)) {
								save(job, byName.get(member), name, result, context, edgesByTable, existing, progress,
										hide, name);
							}
						}
					}
					catch (RuntimeException e) {
						progress.tablesFailed.incrementAndGet();
						if (progress.failures.size() < 100) {
							progress.failures.put(name, Objects.toString(e.getMessage(), e.getClass().getSimpleName()));
						}
						log.warn("Annotation of table {} failed: {}", name, e.getMessage());
					}
					finally {
						progress.tableDone.incrementAndGet();
					}
				}));
			}
			for (Future<?> future : futures) {
				future.get();
			}
		}
		finally {
			pool.shutdownNow();
		}

		// 7. 跨表统一
		progress.phase = "UNIFYING";
		unify(datasourceId, profiles, inDegree);
	}

	private SchemaGraph graph(Integer datasourceId, List<TableInfoBO> tables) {
		List<Document> tableDocs = DocumentConverterUtil.convertTablesToDocuments(datasourceId, tables);
		List<Document> columnDocs = DocumentConverterUtil.convertColumnsToDocuments(datasourceId, tables);
		SchemaServiceImpl.applyFamilies(tables, tableDocs, columnDocs);
		return SchemaGraphBuilder.build(tableDocs, columnDocs, datasourceService.getLogicalRelations(datasourceId),
				new DataAgentProperties.SchemaLinking.JoinGraph());
	}

	private static Set<String> scope(SchemaAnnotationJob job, Set<String> all) {
		if (!SchemaAnnotationJob.SCOPE_TABLES.equals(job.getScope()) || job.getTables() == null) {
			return new java.util.TreeSet<>(all);
		}
		try {
			List<String> wanted = JsonUtil.getObjectMapper().readValue(job.getTables(), new TypeReference<>() {
			});
			Set<String> result = new java.util.TreeSet<>(wanted);
			result.retainAll(all);
			return result;
		}
		catch (JsonProcessingException e) {
			throw new IllegalArgumentException("指定的表格式不正确", e);
		}
	}

	/** 这张表是否需要生成：MISSING 范围下表注释或任一列注释缺失；其他范围都需要 */
	static boolean needsWork(SchemaAnnotationJob job, TableInfoBO table, boolean hide) {
		if (table == null) {
			return false;
		}
		if (hide || !SchemaAnnotationJob.SCOPE_MISSING.equals(job.getScope())) {
			return true;
		}
		if (AnnotationRules.commentMissing(table.getName(), table.getDescription())) {
			return true;
		}
		return table.getColumns() != null && table.getColumns()
			.stream()
			.anyMatch(c -> AnnotationRules.commentMissing(c.getName(), c.getDescription()));
	}

	private static Set<String> columnNames(TableInfoBO table) {
		if (table == null || table.getColumns() == null) {
			return Set.of();
		}
		return table.getColumns().stream().map(ColumnInfoBO::getName).collect(Collectors.toSet());
	}

	/** 抽样一次，计算每列的画像；失败时返回空画像（按空表处理） */
	private Map<String, ColumnProfile> profile(Accessor accessor, DbConfigBO dbConfig, TableInfoBO table) {
		Map<String, ColumnProfile> result = new HashMap<>();
		List<ColumnInfoBO> columns = table.getColumns() == null ? List.of() : table.getColumns();
		if (columns.isEmpty()) {
			return result;
		}
		try {
			DbQueryParameter param = new DbQueryParameter();
			param.setSchema(dbConfig.getSchema());
			param.setSql(SqlUtil.buildSelectSql(dbConfig.getDialectType(), table.getName(), "*",
					Math.max(1, config.getSampleRows())));
			ResultSetBO resultSet = accessor.executeSqlAndReturnObject(dbConfig, param);
			List<Map<String, String>> rows = resultSet == null || resultSet.getData() == null ? List.of()
					: resultSet.getData();
			for (ColumnInfoBO column : columns) {
				List<String> values = new ArrayList<>(rows.size());
				for (Map<String, String> row : rows) {
					values.add(valueOf(row, column.getName()));
				}
				result.put(column.getName(), ColumnProfile.of(values));
			}
		}
		catch (Exception e) {
			log.warn("Sampling table {} failed, generating from names only: {}", table.getName(), e.getMessage());
		}
		return result;
	}

	private static String valueOf(Map<String, String> row, String column) {
		Object value = row.get(column);
		if (value == null) {
			for (Map.Entry<String, String> entry : row.entrySet()) {
				if (entry.getKey().equalsIgnoreCase(column)) {
					value = entry.getValue();
					break;
				}
			}
		}
		return value == null ? null : String.valueOf(value);
	}

	/** 绑定到这个数据源、未删除的业务知识 */
	private List<BusinessKnowledge> knowledge(Integer datasourceId) {
		try {
			return businessKnowledgeMapper.selectByDatasourceId(datasourceId.longValue())
				.stream()
				.filter(k -> k.getIsDeleted() == null || k.getIsDeleted() == 0)
				.toList();
		}
		catch (RuntimeException e) {
			log.warn("Cannot load business knowledge of datasource {}: {}", datasourceId, e.getMessage());
			return List.of();
		}
	}

	/** 库级推断的文字；写入（或沿用人工修改过的）DATABASE 行 */
	private String databaseSummary(SchemaAnnotationJob job, List<TableInfoBO> tables, Map<String, Integer> inDegree,
			List<BusinessKnowledge> knowledge, Map<String, SchemaAnnotation> existing) {
		SchemaAnnotation current = existing
			.get(AnnotationOverlay.key("", "") + "\u0000" + SchemaAnnotation.SCOPE_DATABASE);
		if (current != null && SchemaAnnotation.SOURCE_MANUAL.equals(current.getSource())) {
			return summaryText(current.getDescription());
		}
		List<TableInfoBO> core = tables.stream()
			.sorted(Comparator.comparingInt((TableInfoBO t) -> inDegree.getOrDefault(t.getName(), 0))
				.reversed()
				.thenComparing(TableInfoBO::getName))
			.limit(CORE_TABLES)
			.toList();
		List<String> terms = knowledge.stream()
			.map(BusinessKnowledge::getBusinessTerm)
			.filter(Objects::nonNull)
			.distinct()
			.toList();
		AnnotationOutput.DatabaseResult result = generator
			.inferDatabase(tables.stream().map(TableInfoBO::getName).sorted().toList(), core, terms);
		if (result == null) {
			return current == null ? "" : summaryText(current.getDescription());
		}
		String json;
		try {
			json = JsonUtil.getObjectMapper().writeValueAsString(result);
		}
		catch (JsonProcessingException e) {
			throw new IllegalStateException(e);
		}
		LocalDateTime now = LocalDateTime.now();
		SchemaAnnotation row = SchemaAnnotation.builder()
			.datasourceId(job.getDatasourceId())
			.scope(SchemaAnnotation.SCOPE_DATABASE)
			.tableName("")
			.columnName("")
			.source(SchemaAnnotation.SOURCE_LLM)
			.description(json)
			.status(SchemaAnnotation.STATUS_ACCEPTED)
			.structureHash(AnnotationRules
				.sha256(String.join(",", tables.stream().map(TableInfoBO::getName).sorted().toList())))
			.model(job.getModel())
			.jobId(job.getId())
			.createTime(now)
			.updateTime(now)
			.build();
		upsert(row, current);
		return summaryText(json);
	}

	/** 库级推断 JSON 转成给模型看的文字 */
	static String summaryText(String json) {
		if (json == null || json.isBlank()) {
			return "";
		}
		try {
			AnnotationOutput.DatabaseResult result = JsonUtil.getObjectMapper()
				.readValue(json, AnnotationOutput.DatabaseResult.class);
			StringBuilder text = new StringBuilder();
			if (result.getDomain() != null) {
				text.append("业务领域：").append(result.getDomain()).append('\n');
			}
			if (!result.getConventions().isEmpty()) {
				text.append("命名约定：").append(String.join("；", result.getConventions())).append('\n');
			}
			if (!result.getAbbreviations().isEmpty()) {
				text.append("常见缩写：")
					.append(result.getAbbreviations()
						.entrySet()
						.stream()
						.map(e -> e.getKey() + "=" + e.getValue())
						.collect(Collectors.joining("，")));
			}
			return text.toString().strip();
		}
		catch (JsonProcessingException e) {
			return json;
		}
	}

	private static TableInfoBO hideComments(TableInfoBO table) {
		List<ColumnInfoBO> columns = new ArrayList<>();
		for (ColumnInfoBO column : Objects.requireNonNullElse(table.getColumns(), List.<ColumnInfoBO>of())) {
			columns.add(ColumnInfoBO.builder()
				.name(column.getName())
				.tableName(column.getTableName())
				.type(column.getType())
				.primary(column.isPrimary())
				.notnull(column.isNotnull())
				.build());
		}
		return TableInfoBO.builder()
			.name(table.getName())
			.schema(table.getSchema())
			.primaryKeys(table.getPrimaryKeys())
			.foreignKey(table.getForeignKey())
			.columns(columns)
			.build();
	}

	private static List<String> relations(String table, Map<String, List<SchemaEdge>> edgesByTable,
			Map<String, String> descriptions) {
		List<String> lines = new ArrayList<>();
		for (SchemaEdge edge : edgesByTable.getOrDefault(table, List.of())) {
			boolean outgoing = edge.getFromTable().equals(table);
			String other = outgoing ? edge.getToTable() : edge.getFromTable();
			String line = outgoing ? table + "." + edge.getFromColumn() + " 引用 " + other + "." + edge.getToColumn()
					: other + "." + edge.getFromColumn() + " 引用本表 " + edge.getToColumn();
			String description = descriptions.get(other);
			lines.add("- " + line + "（" + edge.getType().name() + "）"
					+ (description == null ? "" : "；" + other + "：" + description));
			if (lines.size() >= 20) {
				break;
			}
		}
		return lines;
	}

	private static List<String> sameNameHints(TableInfoBO table, Map<String, List<String>> sameName) {
		List<String> lines = new ArrayList<>();
		for (ColumnInfoBO column : Objects.requireNonNullElse(table.getColumns(), List.<ColumnInfoBO>of())) {
			List<String> known = sameName.get(column.getName().toLowerCase(Locale.ROOT));
			if (known == null) {
				continue;
			}
			synchronized (known) {
				known.stream().limit(MAX_SAME_NAME).forEach(line -> lines.add("- " + line));
			}
			if (lines.size() >= 30) {
				break;
			}
		}
		return lines;
	}

	/**
	 * 保存一张表的结果：只保存需要补的（MISSING 范围下原注释缺失的）；人工编辑过的不覆盖。{@code inheritedFrom}
	 * 不为空时是家族成员继承代表表的结果。
	 */
	private void save(SchemaAnnotationJob job, TableInfoBO table, String generatedFor,
			AnnotationOutput.TableResult result, AnnotationGenerator.TableContext context,
			Map<String, List<SchemaEdge>> edgesByTable, Map<String, SchemaAnnotation> existing, Progress progress,
			boolean hide, String inheritedFrom) {
		boolean missingOnly = SchemaAnnotationJob.SCOPE_MISSING.equals(job.getScope()) && !hide;
		LocalDateTime now = LocalDateTime.now();
		Set<String> related = new HashSet<>();
		for (SchemaEdge edge : edgesByTable.getOrDefault(generatedFor, List.of())) {
			if (edge.getFromTable().equals(generatedFor)) {
				related.add(edge.getFromColumn());
			}
			else {
				related.add(edge.getToColumn());
			}
		}
		Map<String, String> confidences = new HashMap<>();
		Map<String, ColumnInfoBO> columns = new HashMap<>();
		for (ColumnInfoBO column : Objects.requireNonNullElse(table.getColumns(), List.<ColumnInfoBO>of())) {
			columns.put(column.getName(), column);
		}
		for (AnnotationOutput.ColumnPart part : result.getColumns()) {
			ColumnInfoBO column = columns.get(part.getName());
			if (column == null
					|| (missingOnly && !AnnotationRules.commentMissing(column.getName(), column.getDescription()))) {
				continue;
			}
			ColumnProfile profile = context.profiles().getOrDefault(part.getName(), ColumnProfile.NONE);
			boolean knowledgeUsed = context.knowledge()
				.stream()
				.anyMatch(m -> m.columnScores().getOrDefault(part.getName(), 0) >= KnowledgeMatcher.EVIDENCE_SCORE)
					&& part.getEvidence().stream().anyMatch(e -> e.contains("业务知识"));
			AnnotationRules.Evidence evidence = new AnnotationRules.Evidence(NameTokens.readable(part.getName()),
					AnnotationRules.sampleSupports(profile, part.getRole()),
					column.isPrimary() || related.contains(part.getName()), knowledgeUsed,
					AnnotationRules.contradicts(profile, part.getRole(), part.getDescription()));
			String confidence = AnnotationRules.confidence(evidence);
			confidences.put(part.getName(), confidence);
			List<String> evidenceText = new ArrayList<>(part.getEvidence());
			if (inheritedFrom != null) {
				evidenceText.add(0, "继承自 " + inheritedFrom);
			}
			SchemaAnnotation row = SchemaAnnotation.builder()
				.datasourceId(job.getDatasourceId())
				.scope(SchemaAnnotation.SCOPE_COLUMN)
				.tableName(table.getName())
				.columnName(column.getName())
				.source(SchemaAnnotation.SOURCE_LLM)
				.description(part.getDescription())
				.synonyms(part.getSynonyms().isEmpty() ? null : String.join(",", part.getSynonyms()))
				.role(part.getRole())
				.confidence(confidence)
				.evidence(json(evidenceText))
				.status(status(job, confidence))
				.originalComment(truncate(column.getDescription(), 1000))
				.structureHash(AnnotationRules.columnHash(table.getName(), column))
				.model(job.getModel())
				.jobId(job.getId())
				.createTime(now)
				.updateTime(now)
				.build();
			if (upsert(row, existing.get(AnnotationOverlay.key(table.getName(), column.getName()) + "\u0000"
					+ SchemaAnnotation.SCOPE_COLUMN))) {
				progress.written.incrementAndGet();
			}
		}
		AnnotationOutput.TablePart tablePart = result.getTable();
		if (tablePart != null
				&& (!missingOnly || AnnotationRules.commentMissing(table.getName(), table.getDescription()))) {
			long confident = confidences.values().stream().filter(c -> !AnnotationRules.LOW.equals(c)).count();
			boolean columnsSupport = !confidences.isEmpty() && confident * 2 >= confidences.size();
			boolean knowledgeUsed = context.knowledge()
				.stream()
				.anyMatch(m -> m.score() >= KnowledgeMatcher.EVIDENCE_SCORE)
					&& tablePart.getEvidence().stream().anyMatch(e -> e.contains("业务知识"));
			boolean nameReadable = !NameTokens.tableCoreTokens(table.getName()).isEmpty()
					&& NameTokens.tableCoreTokens(table.getName()).stream().allMatch(NameTokens::isKnown);
			AnnotationRules.Evidence evidence = new AnnotationRules.Evidence(nameReadable, columnsSupport,
					!edgesByTable.getOrDefault(generatedFor, List.of()).isEmpty(), knowledgeUsed,
					tablePart.getDescription().contains("推测"));
			String confidence = AnnotationRules.confidence(evidence);
			List<String> evidenceText = new ArrayList<>(tablePart.getEvidence());
			if (inheritedFrom != null) {
				evidenceText.add(0, "继承自 " + inheritedFrom);
			}
			SchemaAnnotation row = SchemaAnnotation.builder()
				.datasourceId(job.getDatasourceId())
				.scope(SchemaAnnotation.SCOPE_TABLE)
				.tableName(table.getName())
				.columnName("")
				.source(SchemaAnnotation.SOURCE_LLM)
				.description(tablePart.getDescription())
				.synonyms(tablePart.getSynonyms().isEmpty() ? null : String.join(",", tablePart.getSynonyms()))
				.grain(truncate(tablePart.getGrain(), 255))
				.confidence(confidence)
				.evidence(json(evidenceText))
				.status(status(job, confidence))
				.originalComment(truncate(table.getDescription(), 1000))
				.structureHash(AnnotationRules.tableHash(table))
				.model(job.getModel())
				.jobId(job.getId())
				.createTime(now)
				.updateTime(now)
				.build();
			if (upsert(row, existing
				.get(AnnotationOverlay.key(table.getName(), "") + "\u0000" + SchemaAnnotation.SCOPE_TABLE))) {
				progress.written.incrementAndGet();
			}
		}
	}

	private static String status(SchemaAnnotationJob job, String confidence) {
		return Boolean.TRUE.equals(job.getAutoAcceptHigh()) && AnnotationRules.HIGH.equals(confidence)
				? SchemaAnnotation.STATUS_ACCEPTED : SchemaAnnotation.STATUS_PENDING;
	}

	/** 插入或覆盖；人工编辑过的（未过期）不覆盖。返回是否写入。 */
	private boolean upsert(SchemaAnnotation row, SchemaAnnotation current) {
		SchemaAnnotation latest = current == null ? null : annotationMapper.selectOne(row.getDatasourceId(),
				row.getScope(), row.getTableName(), row.getColumnName());
		if (latest == null) {
			try {
				annotationMapper.insert(row);
				return true;
			}
			catch (org.springframework.dao.DuplicateKeyException e) {
				latest = annotationMapper.selectOne(row.getDatasourceId(), row.getScope(), row.getTableName(),
						row.getColumnName());
				if (latest == null) {
					throw e;
				}
			}
		}
		if (SchemaAnnotation.SOURCE_MANUAL.equals(latest.getSource())
				&& !SchemaAnnotation.STATUS_STALE.equals(latest.getStatus())) {
			return false;
		}
		row.setId(latest.getId());
		annotationMapper.updateContent(row);
		return true;
	}

	/**
	 * 跨表统一（spec 4.9）：列名、类型相同且取值重合度不低于 50%
	 * 的列，统一成置信度最高的描述（相同时取被引用最多的表）。只处理本次画像过的列，人工编辑的不参与。
	 */
	private void unify(Integer datasourceId, Map<String, Map<String, ColumnProfile>> profiles,
			Map<String, Integer> inDegree) {
		Map<String, List<SchemaAnnotation>> groups = new HashMap<>();
		for (SchemaAnnotation annotation : annotationMapper.selectByDatasource(datasourceId)) {
			if (!SchemaAnnotation.SCOPE_COLUMN.equals(annotation.getScope())
					|| !SchemaAnnotation.SOURCE_LLM.equals(annotation.getSource())
					|| SchemaAnnotation.STATUS_STALE.equals(annotation.getStatus())
					|| !profiles.containsKey(annotation.getTableName())) {
				continue;
			}
			groups.computeIfAbsent(annotation.getColumnName().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
				.add(annotation);
		}
		LocalDateTime now = LocalDateTime.now();
		for (List<SchemaAnnotation> group : groups.values()) {
			if (group.size() < 2) {
				continue;
			}
			group.sort(Comparator.comparingInt((SchemaAnnotation a) -> AnnotationRules.rank(a.getConfidence()))
				.reversed()
				.thenComparing(a -> -inDegree.getOrDefault(a.getTableName(), 0))
				.thenComparing(SchemaAnnotation::getTableName));
			SchemaAnnotation best = group.get(0);
			ColumnProfile bestProfile = profiles.get(best.getTableName())
				.getOrDefault(best.getColumnName(), ColumnProfile.NONE);
			for (SchemaAnnotation other : group.subList(1, group.size())) {
				if (best.getDescription().equals(other.getDescription())) {
					continue;
				}
				ColumnProfile profile = profiles.get(other.getTableName())
					.getOrDefault(other.getColumnName(), ColumnProfile.NONE);
				if (bestProfile.overlap(profile) < UNIFY_OVERLAP) {
					continue;
				}
				List<String> evidence = new ArrayList<>(parseList(other.getEvidence()));
				evidence.add("与 " + best.getTableName() + "." + best.getColumnName() + " 统一");
				SchemaAnnotation updated = other.toBuilder()
					.description(best.getDescription())
					.synonyms(best.getSynonyms())
					.role(best.getRole())
					.evidence(json(evidence))
					.updateTime(now)
					.build();
				annotationMapper.updateContent(updated);
			}
		}
	}

	static String json(List<String> items) {
		try {
			return JsonUtil.getObjectMapper().writeValueAsString(items);
		}
		catch (JsonProcessingException e) {
			throw new IllegalStateException(e);
		}
	}

	static List<String> parseList(String json) {
		if (json == null || json.isBlank()) {
			return List.of();
		}
		try {
			return JsonUtil.getObjectMapper().readValue(json, new TypeReference<>() {
			});
		}
		catch (JsonProcessingException e) {
			return List.of(json);
		}
	}

	private static String truncate(String text, int max) {
		return text == null || text.length() <= max ? text : text.substring(0, max);
	}

}
