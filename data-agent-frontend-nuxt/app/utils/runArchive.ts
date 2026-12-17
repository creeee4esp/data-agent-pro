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

import type { Filters, RunEvent, RunTree, RunRow } from '../types/agent-run';
export const numberText = (v: number | null | undefined) =>
	v == null ? '—' : v.toLocaleString('zh-CN');
export const duration = (ns: number | null | undefined) =>
	ns == null
		? '—'
		: ns >= 1e9
			? (ns / 1e9).toFixed(2) + ' s'
			: (ns / 1e6).toLocaleString('zh-CN', { maximumFractionDigits: 2 }) +
				' ms';
// Jackson 的 Instant 可能是 ISO 文本，也可能是带小数的 Unix 秒。
export function when(time?: string | number | null) {
	if (time == null) return '—';
	const date = new Date(typeof time === 'number' ? time * 1000 : time);
	return Number.isNaN(date.getTime())
		? '—'
		: date.toLocaleString('zh-CN', { hour12: false });
}
export const rate = (n: number, d: number) =>
	d ? ((100 * n) / d).toFixed(1) + '%' : '—';
export function query(input: Filters) {
	const f: Filters = {};
	for (const [key, value] of Object.entries(input)) {
		const v = typeof value === 'string' ? value.trim() : value;
		if (v !== '' && v != null) Object.assign(f, { [key]: v });
	}
	if (f.from) f.from = new Date(f.from).toISOString();
	if (f.until) f.until = new Date(f.until).toISOString();
	if (f.from && f.until && f.from >= f.until)
		throw new RangeError('结束时间须晚于开始时间');
	return f;
}
export const labels: Record<string, string> = {
	RUN_STARTED: '运行开始',
	RUN_RESUMED: '恢复执行',
	TOOL_ARGUMENTS_PARSED: '工具参数解析',
	RUN_CREATED: '创建运行',
	EXECUTION_STARTED: '开始执行',
	EXECUTION_ENDED: '执行结束',
	NODE_STARTED: '节点开始',
	NODE_ENDED: '节点结束',
	NODE_STATE_MERGED: '状态合并',
	MODEL_CALL_STARTED: '模型调用',
	MODEL_CALL_COMPLETED: '模型完成',
	MODEL_ATTEMPT_STARTED: '请求尝试',
	MODEL_ATTEMPT_COMPLETED: '请求完成',
	MODEL_ATTEMPT_FAILED: '请求失败',
	MODEL_ATTEMPT_REJECTED: '本地拒绝',
	TOOL_CALL_PROPOSED: '工具提议',
	TOOL_EXTERNAL_REQUEST: '外部工具请求',
	TOOL_RAW_RESULT: '工具原始结果',
	TOOL_BUSINESS_ENTERED: '进入工具方法',
	TOOL_EXECUTION_STARTED: '工具执行',
	TOOL_EXECUTION_COMPLETED: '工具执行结束',
	TOOL_RESULT_DELIVERY_STARTED: '结果回传',
	TOOL_RESULT_DELIVERY_COMPLETED: '结果回传结束',
};
export function title(e: RunEvent, row?: RunRow) {
	const name = labels[e.type] ?? e.type;
	if (row?.kind === 'node') return e.node?.nodeName || name;
	return [name, row?.tool || row?.model].filter(Boolean).join(' · ');
}
export function timeline(tree: RunTree, closed: Set<string>) {
	const rows = new Map(tree.rows.map((r) => [r.start.eventId, r]));
	const parents = new Map<string, string>();
	const children = new Set<string>();
	const seen = new Set<string>();
	return [...tree.events]
		.sort((a, b) => a.sequenceNo - b.sequenceNo)
		.map((event) => {
			const parent = event.parentEventId;
			if (parent && seen.has(parent)) {
				parents.set(event.eventId, parent);
				children.add(parent);
			}
			seen.add(event.eventId);
			return event;
		})
		.flatMap((event) => {
			let depth = 0;
			for (
				let parent = parents.get(event.eventId);
				parent;
				parent = parents.get(parent)
			) {
				if (closed.has(parent)) return [];
				depth++;
			}
			return [
				{
					event,
					depth,
					row: rows.get(event.eventId),
					expandable: children.has(event.eventId),
				},
			];
		});
}
export function related(tree: RunTree, event: RunEvent) {
	const link = event.interaction;
	if (!link) return [];
	return tree.rows.filter(({ start }) => {
		const other = start.interaction;
		if (!other || start.eventId === event.eventId) return false;
		if (link.toolCallId && link.toolCallId === other.toolCallId) return true;
		if (link.modelAttemptId && link.modelAttemptId === other.modelAttemptId)
			return true;
		const ids = [link.receiverCallId, link.modelCallId].filter(Boolean);
		return ids.some(
			(id) => id === other.modelCallId || id === other.receiverCallId,
		);
	});
}
