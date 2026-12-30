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

import { describe, expect, it } from 'vitest';
import {
	abbreviationsToText,
	adviceText,
	annotationJobProgress,
	annotationJobText,
	isAnnotationJobActive,
	parseDatabaseSummary,
	parseEvidence,
	textToAbbreviations,
	type AnnotationJob,
} from './schemaAnnotation';

const base: AnnotationJob = {
	id: 1,
	datasourceId: 3,
	scope: 'MISSING',
	status: 'RUNNING',
	phase: 'GENERATING',
	tableTotal: 40,
	tableDone: 10,
	tablesFailed: 0,
	annotationsWritten: 0,
};

describe('schema annotation helpers', () => {
	it('shows the advice with the current model', () => {
		expect(adviceText('qwen-max')).toContain('当前使用的模型：qwen-max。');
		expect(adviceText(null)).toContain('当前使用的模型：未配置。');
		expect(adviceText('x')).toContain('建议优先按真实业务为表和列补充注释');
	});

	it('describes the job in each phase', () => {
		expect(isAnnotationJobActive(base)).toBe(true);
		expect(annotationJobText(base)).toBe('生成注释 10/40');
		expect(annotationJobProgress(base)).toBe(25);
		expect(annotationJobText({ ...base, phase: 'INFERRING' })).toBe(
			'推断库的业务领域',
		);
		expect(annotationJobProgress({ ...base, phase: 'UNIFYING' })).toBeNull();
		expect(annotationJobText({ ...base, status: 'PENDING' })).toBe('排队中');
		expect(
			annotationJobText({
				...base,
				status: 'SUCCEEDED',
				annotationsWritten: 120,
				tablesFailed: 2,
			}),
		).toBe('生成完成：40 张表，120 条注释，2 张表失败');
		expect(
			annotationJobText({
				...base,
				status: 'FAILED',
				errorMsg: '没有启用的对话模型',
			}),
		).toBe('生成失败：没有启用的对话模型');
		expect(isAnnotationJobActive({ ...base, status: 'FAILED' })).toBe(false);
		expect(annotationJobText(null)).toBe('尚未生成');
	});

	it('parses evidence and the database summary', () => {
		expect(parseEvidence('["名字：pay + amt","样本：12.50"]')).toEqual([
			'名字：pay + amt',
			'样本：12.50',
		]);
		expect(parseEvidence('not json')).toEqual(['not json']);
		expect(parseEvidence(null)).toEqual([]);
		const summary = parseDatabaseSummary(
			'{"domain":"零售","conventions":["dwd_ 明细层"],"abbreviations":{"cst":"客户"}}',
		);
		expect(summary.domain).toBe('零售');
		expect(summary.conventions).toEqual(['dwd_ 明细层']);
		expect(parseDatabaseSummary('随便写的').domain).toBe('随便写的');
	});

	it('round-trips abbreviations as text', () => {
		const text = abbreviationsToText({ cst: '客户', amt: '金额' });
		expect(text).toBe('cst=客户\namt=金额');
		expect(textToAbbreviations(text + '\n坏行\n=空\n x = y ')).toEqual({
			cst: '客户',
			amt: '金额',
			x: 'y',
		});
	});
});
