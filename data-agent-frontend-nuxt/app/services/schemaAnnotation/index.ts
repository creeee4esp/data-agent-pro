/*
 * Copyright 2026 the original author or authors.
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

/**
 * @description 用大模型补充表和列的注释（docs/specs/2026-12-30-schema-annotation-spec.md 第 7.1 节）
 */

import axios from 'axios';
import type {
	AnnotationJob,
	DatabaseSummary,
	SchemaAnnotation,
	TableSummary,
} from '@/utils/schemaAnnotation';

export interface ApiResponse<T> {
	success: boolean;
	message?: string;
	data?: T;
}

export interface GenerateRequest {
	scope: 'MISSING' | 'ALL' | 'TABLES';
	tables?: string[];
	hideComments?: boolean;
	autoAcceptHigh?: boolean;
}

export interface TablePage {
	items: TableSummary[];
	total: number;
}

const base = (datasourceId: number) =>
	`/api/datasource/${datasourceId}/annotations`;

/** 后端返回 4xx/5xx 时取出 message */
function messageOf(error: unknown, fallback: string): string {
	const data = (error as { response?: { data?: { message?: string } } })
		?.response?.data;
	return data?.message || (error instanceof Error ? error.message : fallback);
}

async function unwrap<T>(
	request: Promise<{ data: ApiResponse<T> }>,
	fallback: string,
): Promise<ApiResponse<T>> {
	try {
		return (await request).data;
	} catch (error) {
		throw new Error(messageOf(error, fallback));
	}
}

class SchemaAnnotationService {
	generate(datasourceId: number, body: GenerateRequest) {
		return unwrap(
			axios.post<ApiResponse<AnnotationJob>>(
				`${base(datasourceId)}/generate`,
				body,
			),
			'提交生成任务失败',
		);
	}

	status(datasourceId: number) {
		return unwrap(
			axios.get<
				ApiResponse<{ job: AnnotationJob | null; model: string | null }>
			>(`${base(datasourceId)}/generate/status`),
			'获取生成状态失败',
		);
	}

	tables(
		datasourceId: number,
		params: {
			status?: string;
			confidence?: string;
			keyword?: string;
			page: number;
			size: number;
		},
	) {
		return unwrap(
			axios.get<ApiResponse<TablePage>>(`${base(datasourceId)}/tables`, {
				params,
			}),
			'获取表列表失败',
		);
	}

	table(datasourceId: number, tableName: string) {
		return unwrap(
			axios.get<ApiResponse<SchemaAnnotation[]>>(
				`${base(datasourceId)}/tables/${encodeURIComponent(tableName)}`,
			),
			'获取注释失败',
		);
	}

	update(
		datasourceId: number,
		id: number,
		body: {
			action: 'ACCEPT' | 'REJECT' | 'EDIT';
			description?: string;
			synonyms?: string;
		},
	) {
		return unwrap(
			axios.put<ApiResponse<SchemaAnnotation>>(
				`${base(datasourceId)}/${id}`,
				body,
			),
			'保存失败',
		);
	}

	batch(
		datasourceId: number,
		body: {
			action: 'ACCEPT' | 'REJECT';
			tableName?: string;
			confidence?: string;
		},
	) {
		return unwrap(
			axios.post<ApiResponse<number>>(`${base(datasourceId)}/batch`, body),
			'批量操作失败',
		);
	}

	database(datasourceId: number) {
		return unwrap(
			axios.get<ApiResponse<SchemaAnnotation | null>>(
				`${base(datasourceId)}/database`,
			),
			'获取库级推断失败',
		);
	}

	updateDatabase(datasourceId: number, body: DatabaseSummary) {
		return unwrap(
			axios.put<ApiResponse<SchemaAnnotation>>(
				`${base(datasourceId)}/database`,
				body,
			),
			'保存库级推断失败',
		);
	}

	exportUrl(datasourceId: number) {
		return `${base(datasourceId)}/export`;
	}
}

export default new SchemaAnnotationService();
