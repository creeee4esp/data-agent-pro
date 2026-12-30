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
package com.alibaba.cloud.ai.dataagent.controller;

import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotation;
import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotationJob;
import com.alibaba.cloud.ai.dataagent.exception.InternalServerException;
import com.alibaba.cloud.ai.dataagent.exception.InvalidInputException;
import com.alibaba.cloud.ai.dataagent.service.annotation.AnnotationOutput;
import com.alibaba.cloud.ai.dataagent.service.annotation.SchemaAnnotationJobService;
import com.alibaba.cloud.ai.dataagent.service.annotation.SchemaAnnotationService;
import com.alibaba.cloud.ai.dataagent.service.datasource.DatasourceService;
import com.alibaba.cloud.ai.dataagent.vo.ApiResponse;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 用大模型补充表和列的注释（docs/specs/2026-12-30-schema-annotation-spec.md 第 7 节）。
 */
@Slf4j
@RestController
@RequestMapping("/api/datasource/{datasourceId}/annotations")
@CrossOrigin(origins = "*")
@AllArgsConstructor
public class SchemaAnnotationController {

	private final SchemaAnnotationJobService jobService;

	private final SchemaAnnotationService annotationService;

	private final DatasourceService datasourceService;

	@Data
	public static class GenerateRequest {

		/** MISSING（默认）/ ALL / TABLES */
		private String scope = SchemaAnnotationJob.SCOPE_MISSING;

		private List<String> tables;

		/** 评估模式：生成时隐藏原注释 */
		private boolean hideComments;

		/** 高置信度的注释自动采用 */
		private boolean autoAcceptHigh;

	}

	@Data
	public static class UpdateRequest {

		/** ACCEPT / REJECT / EDIT */
		private String action;

		private String description;

		private String synonyms;

	}

	@Data
	public static class BatchRequest {

		/** ACCEPT / REJECT */
		private String action;

		/** 只处理这张表；为空处理整个数据源 */
		private String tableName;

		/** 只处理这个置信度；为空不限 */
		private String confidence;

	}

	/** 提交生成任务；这个数据源已有任务在执行时返回那个任务 */
	@PostMapping("/generate")
	public ApiResponse<SchemaAnnotationJob> generate(@PathVariable Integer datasourceId,
			@RequestBody(required = false) GenerateRequest request) {
		checkDatasource(datasourceId);
		GenerateRequest body = request == null ? new GenerateRequest() : request;
		try {
			SchemaAnnotationJobService.Submission submission = jobService.submit(datasourceId, body.getScope(),
					body.getTables(), body.isHideComments(), body.isAutoAcceptHigh());
			return ApiResponse.success(submission.created() ? "已开始生成注释" : "已有生成任务在进行", submission.job());
		}
		catch (IllegalArgumentException | IllegalStateException e) {
			throw new InvalidInputException(e.getMessage());
		}
		catch (RuntimeException e) {
			log.error("Failed to submit annotation job for datasource {}", datasourceId, e);
			throw new InternalServerException("提交生成任务失败：" + e.getMessage());
		}
	}

	/** 最近一次生成任务和当前使用的模型 */
	@GetMapping("/generate/status")
	public ApiResponse<Map<String, Object>> status(@PathVariable Integer datasourceId) {
		SchemaAnnotationJob job = jobService.latest(datasourceId);
		String model = null;
		try {
			model = jobService.currentModelName();
		}
		catch (RuntimeException e) {
			log.warn("Cannot read the active chat model: {}", e.getMessage());
		}
		java.util.HashMap<String, Object> data = new java.util.HashMap<>();
		data.put("job", job);
		data.put("model", model);
		return ApiResponse.success("操作成功", data);
	}

	@GetMapping("/tables")
	public ApiResponse<SchemaAnnotationService.Page<SchemaAnnotationService.TableSummary>> tables(
			@PathVariable Integer datasourceId, @RequestParam(required = false) String status,
			@RequestParam(required = false) String confidence, @RequestParam(required = false) String keyword,
			@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "50") int size) {
		return ApiResponse.success("操作成功", annotationService.tables(datasourceId, status, confidence, keyword,
				Math.max(1, page), Math.min(500, Math.max(1, size))));
	}

	@GetMapping("/tables/{tableName}")
	public ApiResponse<List<SchemaAnnotation>> table(@PathVariable Integer datasourceId,
			@PathVariable String tableName) {
		return ApiResponse.success("操作成功", annotationService.table(datasourceId, tableName));
	}

	@PutMapping("/{annotationId}")
	public ApiResponse<SchemaAnnotation> update(@PathVariable Integer datasourceId, @PathVariable Long annotationId,
			@RequestBody UpdateRequest request) {
		try {
			return ApiResponse.success("已保存", annotationService.update(datasourceId, annotationId,
					String.valueOf(request.getAction()), request.getDescription(), request.getSynonyms()));
		}
		catch (IllegalArgumentException e) {
			throw new InvalidInputException(e.getMessage());
		}
	}

	@PostMapping("/batch")
	public ApiResponse<Integer> batch(@PathVariable Integer datasourceId, @RequestBody BatchRequest request) {
		try {
			int count = annotationService.batch(datasourceId, request.getTableName(), request.getConfidence(),
					String.valueOf(request.getAction()));
			return ApiResponse.success("已处理 " + count + " 条", count);
		}
		catch (IllegalArgumentException e) {
			throw new InvalidInputException(e.getMessage());
		}
	}

	@GetMapping("/database")
	public ApiResponse<SchemaAnnotation> database(@PathVariable Integer datasourceId) {
		return ApiResponse.success("操作成功", annotationService.database(datasourceId));
	}

	@PutMapping("/database")
	public ApiResponse<SchemaAnnotation> updateDatabase(@PathVariable Integer datasourceId,
			@RequestBody AnnotationOutput.DatabaseResult request) {
		checkDatasource(datasourceId);
		try {
			return ApiResponse.success("已保存", annotationService.updateDatabase(datasourceId, request));
		}
		catch (IllegalArgumentException e) {
			throw new InvalidInputException(e.getMessage());
		}
	}

	/** 导出 CSV（UTF-8 带 BOM，Excel 可直接打开） */
	@GetMapping("/export")
	public ResponseEntity<byte[]> export(@PathVariable Integer datasourceId) {
		byte[] body = annotationService.exportCsv(datasourceId).getBytes(StandardCharsets.UTF_8);
		return ResponseEntity.ok()
			.header(HttpHeaders.CONTENT_DISPOSITION,
					"attachment; filename=\"schema-annotations-" + datasourceId + ".csv\"")
			.contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
			.body(body);
	}

	private void checkDatasource(Integer datasourceId) {
		if (datasourceService.getDatasourceById(datasourceId) == null) {
			throw new InvalidInputException("数据源不存在");
		}
	}

}
