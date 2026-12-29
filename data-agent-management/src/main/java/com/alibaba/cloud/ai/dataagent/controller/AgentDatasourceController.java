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
package com.alibaba.cloud.ai.dataagent.controller;

import com.alibaba.cloud.ai.dataagent.dto.datasource.ToggleDatasourceDTO;
import com.alibaba.cloud.ai.dataagent.dto.datasource.UpdateDatasourceTablesDTO;
import com.alibaba.cloud.ai.dataagent.entity.AgentDatasource;
import com.alibaba.cloud.ai.dataagent.entity.SchemaInitJob;
import com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus;
import com.alibaba.cloud.ai.dataagent.exception.InternalServerException;
import com.alibaba.cloud.ai.dataagent.exception.InvalidInputException;
import com.alibaba.cloud.ai.dataagent.service.datasource.AgentDatasourceService;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaInitJobService;
import com.alibaba.cloud.ai.dataagent.vo.ApiResponse;
import java.util.List;
import java.util.Optional;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * Agent Schema Initialization Controller Handles agent's database Schema initialization
 * to vector storage
 */
@Slf4j
@RestController
@RequestMapping("/api/agent/{agentId}/datasources")
@CrossOrigin(origins = "*")
@AllArgsConstructor
public class AgentDatasourceController {

	private final AgentDatasourceService agentDatasourceService;

	private final SchemaInitJobService schemaInitJobService;

	/**
	 * 提交数据源同步任务（incremental sync spec 第 7 节），立即返回任务。数据源已有未结束的任务时返回那个任务。
	 * @param mode INCREMENTAL 增量同步（默认）或 FULL 全量重建
	 */
	@PostMapping("/init")
	public ApiResponse<SchemaInitJob> initSchema(@PathVariable Long agentId,
			@RequestParam(defaultValue = "INCREMENTAL") String mode) {
		SchemaInitJobStatus.Mode syncMode;
		try {
			syncMode = SchemaInitJobStatus.Mode.valueOf(mode.toUpperCase(java.util.Locale.ROOT));
		}
		catch (IllegalArgumentException e) {
			throw new InvalidInputException("mode 只能是 INCREMENTAL 或 FULL");
		}
		AgentDatasource agentDatasource;
		try {
			agentDatasource = agentDatasourceService.getCurrentAgentDatasource(agentId);
		}
		catch (IllegalStateException e) {
			throw new InvalidInputException("当前智能体没有启用的数据源，请先绑定并启用数据源");
		}
		Integer datasourceId = agentDatasource.getDatasourceId();
		List<String> tables = Optional.ofNullable(agentDatasource.getSelectTables()).orElse(List.of());
		if (datasourceId == null) {
			throw new InvalidInputException("数据源ID不能为空");
		}
		if (tables.isEmpty()) {
			throw new InvalidInputException("表列表不能为空");
		}
		try {
			SchemaInitJobService.Submission submission = schemaInitJobService.submit(agentId, datasourceId, tables,
					SchemaInitJobStatus.Trigger.MANUAL, syncMode);
			return ApiResponse.success(submission.created() ? "已开始同步" : "已有同步任务在进行", submission.job());
		}
		catch (RuntimeException e) {
			log.error("Failed to submit schema init job for agent: {}", agentId, e);
			throw new InternalServerException("提交初始化任务失败：%s".formatted(e.getMessage()));
		}
	}

	/** 当前启用数据源最近一次的初始化任务；没有启用的数据源或从没初始化过时 data 为 null。 */
	@GetMapping("/init/status")
	public ApiResponse<SchemaInitJob> getInitStatus(@PathVariable Long agentId) {
		Integer datasourceId;
		try {
			datasourceId = agentDatasourceService.getCurrentAgentDatasource(agentId).getDatasourceId();
		}
		catch (IllegalStateException e) {
			return ApiResponse.success("当前智能体没有启用的数据源", null);
		}
		return ApiResponse.success("操作成功", datasourceId == null ? null : schemaInitJobService.latest(datasourceId));
	}

	/** Get list of data sources configured for agent */
	@GetMapping
	public ApiResponse<List<AgentDatasource>> getAgentDatasource(@PathVariable Long agentId) {
		try {
			log.info("Getting datasources for agent: {}", agentId);
			List<AgentDatasource> datasources = agentDatasourceService.getAgentDatasource(agentId);
			log.info("Successfully retrieved {} datasources for agent: {}", datasources.size(), agentId);
			return ApiResponse.success("操作成功", datasources);
		}
		catch (Exception e) {
			log.error("Failed to get datasources for agent: {}", agentId, e);
			throw new InvalidInputException("获取数据源失败：%s".formatted(e.getMessage()), List.of());
		}
	}

	@GetMapping("/active")
	public ApiResponse<AgentDatasource> getActiveAgentDatasource(@PathVariable Long agentId) {
		try {
			log.info("Getting active datasource for agent: {}", agentId);
			AgentDatasource datasource = agentDatasourceService.getCurrentAgentDatasource(agentId);
			return ApiResponse.success("操作成功", datasource);
		}
		catch (Exception e) {
			log.error("Failed to get active datasource for agent: {}", agentId, e);
			throw new InvalidInputException("获取数据源失败：%s".formatted(e.getMessage()), List.of());
		}
	}

	/** Add data source for agent */
	@PostMapping("/{datasourceId}")
	public ApiResponse<AgentDatasource> addDatasourceToAgent(@PathVariable Long agentId,
			@PathVariable Integer datasourceId) {
		try {
			if (datasourceId == null) {
				throw new InvalidInputException("数据源ID不能为空");
			}

			AgentDatasource agentDatasource = agentDatasourceService.addDatasourceToAgent(agentId, datasourceId);
			return ApiResponse.success("数据源添加成功", agentDatasource);
		}
		catch (Exception e) {
			throw new InternalServerException("数据源添加失败：%s".formatted(e.getMessage()));
		}
	}

	/**
	 * 更新选择的数据表。保存成功后对这个数据源提交一次增量同步（incremental sync spec R2），返回体的 data 是任务；选表为空时不同步，data
	 * 为 null。提交同步失败不影响保存结果。
	 */
	@PostMapping("/tables")
	public ApiResponse<SchemaInitJob> updateDatasourceTables(@PathVariable Long agentId,
			@RequestBody @Validated UpdateDatasourceTablesDTO dto) {
		try {
			dto.setTables(Optional.ofNullable(dto.getTables()).orElse(List.of()));
			agentDatasourceService.updateDatasourceTables(agentId, dto.getDatasourceId(), dto.getTables());
		}
		catch (Exception e) {
			log.error("Error: ", e);
			throw new InternalServerException("更新失败：%s".formatted(e.getMessage()));
		}
		if (dto.getTables().isEmpty()) {
			return ApiResponse.success("更新成功", null);
		}
		try {
			SchemaInitJobService.Submission submission = schemaInitJobService.submit(agentId, dto.getDatasourceId(),
					dto.getTables(), SchemaInitJobStatus.Trigger.TABLES_SAVED, SchemaInitJobStatus.Mode.INCREMENTAL);
			return ApiResponse.success(submission.created() ? "更新成功，已开始同步" : "更新成功，当前同步结束后会再同步一次", submission.job());
		}
		catch (RuntimeException e) {
			log.error("Failed to submit schema sync after saving tables for agent {}", agentId, e);
			return ApiResponse.success("更新成功，但自动同步提交失败，请手动同步", null);
		}
	}

	/** Remove data source association from agent */
	@DeleteMapping("/{datasourceId}")
	public ApiResponse<?> removeDatasourceFromAgent(@PathVariable Long agentId, @PathVariable Integer datasourceId) {
		try {
			agentDatasourceService.removeDatasourceFromAgent(agentId, datasourceId);
			return ApiResponse.success("数据源已移除");
		}
		catch (Exception e) {
			throw new InternalServerException("移除失败：%s".formatted(e.getMessage()));
		}
	}

	/** 启用/禁用智能体的数据源 */
	@PutMapping("/toggle")
	public ApiResponse<AgentDatasource> toggleDatasourceForAgent(@PathVariable Long agentId,
			@RequestBody ToggleDatasourceDTO dto) {
		try {
			Boolean isActive = dto.getIsActive();
			Integer datasourceId = dto.getDatasourceId();
			if (isActive == null || datasourceId == null) {
				throw new InvalidInputException("激活状态不能为空");
			}
			AgentDatasource agentDatasource = agentDatasourceService.toggleDatasourceForAgent(agentId,
					dto.getDatasourceId(), isActive);
			return ApiResponse.success(isActive ? "数据源已启用" : "数据源已禁用", agentDatasource);
		}
		catch (Exception e) {
			throw new InternalServerException("操作失败：%s".formatted(e.getMessage()));
		}
	}

}
