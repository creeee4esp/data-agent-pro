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
 * 补充注释（docs/specs/2026-12-30-schema-annotation-spec.md 第 7 节）的类型、文字和小工具。
 */

export type AnnotationStatus = 'PENDING' | 'ACCEPTED' | 'REJECTED' | 'STALE';
export type Confidence = 'HIGH' | 'MEDIUM' | 'LOW';

export interface SchemaAnnotation {
	id: number;
	datasourceId: number;
	scope: 'DATABASE' | 'TABLE' | 'COLUMN';
	tableName: string;
	columnName: string;
	source: 'LLM' | 'MANUAL';
	description: string;
	synonyms?: string | null;
	role?: string | null;
	grain?: string | null;
	confidence?: Confidence | null;
	evidence?: string | null;
	status: AnnotationStatus;
	originalComment?: string | null;
	model?: string | null;
	updateTime?: string | null;
}

export interface TableSummary {
	tableName: string;
	total: number;
	pending: number;
	accepted: number;
	rejected: number;
	stale: number;
	high: number;
	medium: number;
	low: number;
	priority: number;
}

export interface AnnotationJob {
	id: number;
	datasourceId: number;
	scope: 'MISSING' | 'ALL' | 'TABLES';
	hideComments?: boolean;
	autoAcceptHigh?: boolean;
	model?: string | null;
	status: 'PENDING' | 'RUNNING' | 'SUCCEEDED' | 'FAILED';
	phase?: 'PROFILING' | 'INFERRING' | 'GENERATING' | 'UNIFYING' | null;
	tableTotal: number;
	tableDone: number;
	tablesFailed: number;
	annotationsWritten: number;
	errorMsg?: string | null;
	errorDetail?: string | null;
	finishTime?: string | null;
}

export interface DatabaseSummary {
	domain?: string | null;
	conventions: string[];
	abbreviations: Record<string, string>;
}

/** 建议性提示（spec 7.3） */
export function adviceText(model: string | null | undefined): string {
	return (
		'建议优先按真实业务为表和列补充注释。大模型生成的注释可能不准确，会影响后续查询的准确率；' +
		'请尽量使用能力较强的模型，并在采用前人工审核。当前使用的模型：' +
		(model || '未配置') +
		'。'
	);
}

export const CONFIDENCE_LABEL: Record<Confidence, string> = {
	HIGH: '高',
	MEDIUM: '中',
	LOW: '低',
};
export const CONFIDENCE_COLOR: Record<Confidence, string> = {
	HIGH: 'success',
	MEDIUM: 'warning',
	LOW: 'error',
};
export const STATUS_LABEL: Record<AnnotationStatus, string> = {
	PENDING: '待审核',
	ACCEPTED: '已采用',
	REJECTED: '已拒绝',
	STALE: '已过期',
};

/** 列的用途（后端 AnnotationGenerator 的 ROLES） */
export const ROLE_LABEL: Record<string, string> = {
	PRIMARY_KEY: '主键',
	FOREIGN_KEY: '外键（关联其他表）',
	DIMENSION: '维度（用于分组、筛选）',
	MEASURE: '度量（用于求和、平均）',
	TIME: '时间',
	ATTRIBUTE: '普通属性',
};

export function roleLabel(role: string | null | undefined): string {
	if (!role) return '';
	return ROLE_LABEL[role] ?? role;
}

/** 页面上的字段说明 */
export const FIELD_HELP = {
	originalComment: '数据库里本来就有的注释；"—" 表示没有注释。',
	description:
		'大模型给出的候选描述。"又称" 是同义词，用户提问时用这些词也能找到这一列；"粒度" 说明表的一行代表什么；"依据" 是模型给出的理由。',
	confidence:
		'按依据的种类数由规则计算：列名能看懂、样例数据格式对得上、有主外键关系、用到了业务知识。2 种及以上为高，1 种为中，没有或有矛盾为低。"人工" 表示是你改过的。',
	status:
		'待审核：还没处理；已采用：会写入向量库，影响问数查询；已拒绝：不使用；已过期：生成后表结构变了，不再生效。',
	database:
		'生成时大模型先对整个库做的总体判断，生成每张表的注释时都会参考。改对这里（尤其是缩写），之后生成的注释会更准。',
};

export function isAnnotationJobActive(
	job: AnnotationJob | null | undefined,
): boolean {
	return !!job && (job.status === 'PENDING' || job.status === 'RUNNING');
}

const PHASE_LABEL: Record<string, string> = {
	PROFILING: '抽样分析',
	INFERRING: '推断库的业务领域',
	GENERATING: '生成注释',
	UNIFYING: '统一同名列',
};

/** 生成任务的一行状态 */
export function annotationJobText(
	job: AnnotationJob | null | undefined,
): string {
	if (!job) return '尚未生成';
	switch (job.status) {
		case 'PENDING':
			return '排队中';
		case 'RUNNING': {
			const phase = PHASE_LABEL[job.phase ?? ''] ?? '处理中';
			const counted = job.phase === 'PROFILING' || job.phase === 'GENERATING';
			return counted && job.tableTotal > 0
				? `${phase} ${job.tableDone}/${job.tableTotal}`
				: phase;
		}
		case 'SUCCEEDED': {
			const failed = job.tablesFailed ? `，${job.tablesFailed} 张表失败` : '';
			return `生成完成：${job.tableTotal} 张表，${job.annotationsWritten} 条注释${failed}`;
		}
		case 'FAILED':
			return `生成失败：${job.errorMsg || '未知原因'}`;
		default:
			return '';
	}
}

/** 进度百分比；未知时为 null */
export function annotationJobProgress(
	job: AnnotationJob | null | undefined,
): number | null {
	if (!job || job.status !== 'RUNNING' || job.tableTotal <= 0) return null;
	if (job.phase !== 'PROFILING' && job.phase !== 'GENERATING') return null;
	return Math.min(100, Math.round((job.tableDone / job.tableTotal) * 100));
}

/** 依据（JSON 数组）解析成列表 */
export function parseEvidence(evidence: string | null | undefined): string[] {
	if (!evidence) return [];
	try {
		const value = JSON.parse(evidence);
		return Array.isArray(value) ? value.map(String) : [String(value)];
	} catch {
		return [evidence];
	}
}

/** 库级推断（JSON）解析；格式不对时只放 domain */
export function parseDatabaseSummary(
	description: string | null | undefined,
): DatabaseSummary {
	const empty: DatabaseSummary = {
		domain: '',
		conventions: [],
		abbreviations: {},
	};
	if (!description) return empty;
	try {
		const value = JSON.parse(description);
		return {
			domain: value.domain ?? '',
			conventions: Array.isArray(value.conventions)
				? value.conventions.map(String)
				: [],
			abbreviations:
				value.abbreviations && typeof value.abbreviations === 'object'
					? value.abbreviations
					: {},
		};
	} catch {
		return { ...empty, domain: description };
	}
}

/** 缩写写成多行文本 "cst=客户" 和解析回去 */
export function abbreviationsToText(
	abbreviations: Record<string, string>,
): string {
	return Object.entries(abbreviations)
		.map(([key, value]) => `${key}=${value}`)
		.join('\n');
}

export function textToAbbreviations(text: string): Record<string, string> {
	const result: Record<string, string> = {};
	for (const line of text.split('\n')) {
		const at = line.indexOf('=');
		if (at <= 0) continue;
		const key = line.slice(0, at).trim();
		const value = line.slice(at + 1).trim();
		if (key && value) result[key] = value;
	}
	return result;
}
