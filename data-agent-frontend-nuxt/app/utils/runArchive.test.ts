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
	timeline,
	related,
	query,
	numberText,
	rate,
	duration,
	when,
} from './runArchive';
import type { RunEvent, RunTree } from '../types/agent-run';

describe('归档时间与统计口径', () => {
	it('WebFlux 秒级时间与 Spring Boot ISO 时间指向同一时刻', () => {
		expect(when(1797222791.254)).toBe(when('2026-12-14T04:33:11.254Z'));
		expect(when(null)).toBe('—');
	});
	it('保留真实零且不以零替代未知值', () => {
		expect([
			numberText(0),
			numberText(null),
			rate(0, 0),
			rate(1, 4),
			duration(null),
			duration(12000000),
		]).toEqual(['0', '—', '—', '25.0%', '—', '12 ms']);
	});
	it('空条件不污染筛选，保留第 0 项偏移，日期按 UTC 提交', () => {
		expect(
			query({
				agent: ' ',
				model: ' flash ',
				offset: 0,
				from: '2026-08-02T00:00:00+08:00',
			}),
		).toEqual({ model: 'flash', offset: 0, from: '2026-08-01T16:00:00.000Z' });
		expect(() => query({ from: '2026-01-01', until: '2026-01-01' })).toThrow(
			RangeError,
		);
	});
});
describe('运行链路', () => {
	const ev = (
		eventId: string,
		sequenceNo: number,
		parentEventId: string | null = null,
	) => ({ eventId, sequenceNo, parentEventId }) as RunEvent;
	it('按序号恢复无序事件，仅折叠有明确父事件的后代', () => {
		const tree = {
			events: [
				ev('retry', 5, 'orphan'),
				ev('call', 3, 'node'),
				ev('node', 2, 'run'),
				ev('attempt', 4, 'call'),
				ev('run', 1),
			],
			rows: [],
		} as unknown as RunTree;
		expect(timeline(tree, new Set()).map((r) => r.depth)).toEqual([
			0, 1, 2, 3, 0,
		]);
		expect(
			timeline(tree, new Set(['node'])).map((r) => r.event.eventId),
		).toEqual(['run', 'node', 'retry']);
		expect(tree.events[0]?.eventId).toBe('retry');
	});
	it('以工具、提议及接收调用标识关联多轮，排除同名的其他调用', () => {
		const starts = [
			{ modelCallId: 'first' },
			{ modelCallId: 'first', toolCallId: 'tool' },
			{ modelCallId: 'first', toolCallId: 'tool', receiverCallId: 'second' },
			{ modelCallId: 'second' },
			{ modelCallId: 'unrelated' },
		].map((interaction, i) => ({ ...ev(String(i), i), interaction }));
		const tree = {
			rows: starts.map((start) => ({ start })),
		} as unknown as RunTree;
		expect(
			related(tree, tree.rows[2]!.start).map((r) => r.start.eventId),
		).toEqual(['0', '1', '3']);
		expect(
			related(tree, tree.rows[3]!.start).map((r) => r.start.eventId),
		).toEqual(['2']);
	});
});
