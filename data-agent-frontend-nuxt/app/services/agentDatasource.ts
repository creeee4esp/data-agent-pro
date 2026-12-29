/*
 * Copyright 2024-2025 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { $fetch } from 'ofetch';
import type { Datasource } from './datasource';
import type { SchemaInitJob } from '@/utils/schemaInitJob';

export interface ApiResponse<T> {
	success: boolean;
	message?: string;
	data?: T;
}

export interface AgentDatasource {
	id?: number;
	agentId?: number;
	datasourceId?: number;
	isActive?: number;
	selectTables?: string[];
	datasource?: Datasource;
}

export interface UpdateDatasourceTablesDto {
	datasourceId?: number;
	tables?: string[];
}

const BASE_URL_FUNC = (agentId: string) => `/api/agent/${agentId}/datasources`;

class AgentDatasourceService {
	/**
	 * 提交数据源同步任务，立即返回任务；已有未结束的任务时返回那个任务
	 * @param agentId 智能体ID
	 * @param mode INCREMENTAL 增量同步（默认），FULL 全量重建
	 */
	async initSchema(
		agentId: string,
		mode: 'INCREMENTAL' | 'FULL' = 'INCREMENTAL',
	): Promise<ApiResponse<SchemaInitJob>> {
		return await $fetch<ApiResponse<SchemaInitJob>>(`${BASE_URL_FUNC(agentId)}/init`, {
			method: 'POST',
			query: { mode },
		});
	}

	/**
	 * 当前启用数据源最近一次的初始化任务；从没初始化过时 data 为空
	 * @param agentId 智能体ID
	 */
	async getInitStatus(agentId: string): Promise<ApiResponse<SchemaInitJob | null>> {
		return await $fetch<ApiResponse<SchemaInitJob | null>>(`${BASE_URL_FUNC(agentId)}/init/status`);
	}

	/**
	 * 获取当前激活的智能体数据源
	 * @param agentId 智能体ID
	 */
	async getActiveAgentDatasource(agentId: string): Promise<ApiResponse<AgentDatasource>> {
		return await $fetch<ApiResponse<AgentDatasource>>(
			`${BASE_URL_FUNC(agentId)}/active`,
		);
	}

	/**
	 * 为智能体添加数据源关联
	 * @param agentId 智能体ID
	 * @param datasourceId 数据源ID
	 */
	async addDatasourceToAgent(agentId: string, datasourceId: number): Promise<ApiResponse<AgentDatasource>> {
		return await $fetch<ApiResponse<AgentDatasource>>(`${BASE_URL_FUNC(agentId)}/${datasourceId}`, {
			method: 'POST',
		});
	}

	/**
	 * 更新智能体数据源选中的表；保存后后端自动提交一次增量同步，data 是同步任务（选表为空时为空）
	 * @param agentId 智能体ID
	 * @param dto 更新参数
	 */
	async updateDatasourceTables(
		agentId: string,
		dto: UpdateDatasourceTablesDto,
	): Promise<ApiResponse<SchemaInitJob | null>> {
		return await $fetch<ApiResponse<SchemaInitJob | null>>(`${BASE_URL_FUNC(agentId)}/tables`, {
			method: 'POST',
			body: dto,
		});
	}
}

export default new AgentDatasourceService();
