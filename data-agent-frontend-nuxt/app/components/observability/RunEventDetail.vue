<!--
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
 -->

<template>
	<header class="d-flex align-center flex-wrap pa-4 border-b ga-2">
		<span class="text-medium-emphasis text-body-2"
			>#{{ event.sequenceNo }}</span
		>
		<h2 class="text-subtitle-1 font-weight-bold run-value">
			{{ title(start, row) }}
		</h2>
		<v-spacer /><RunStatusBadge :status="end?.status || start.status" />
	</header>
	<div class="details pa-4 custom-scrollbar">
		<div class="d-flex flex-wrap align-center ga-2 mb-3">
			<v-chip size="small">{{ event.type }}</v-chip>
			<v-btn
				v-if="parent"
				variant="text"
				size="small"
				color="primary"
				@click="emit('select', parent)"
				>父事件 #{{ parent.sequenceNo }}</v-btn
			>
			<v-btn
				v-if="paired"
				variant="text"
				size="small"
				color="primary"
				@click="emit('select', paired)"
				>关联事件 #{{ paired.sequenceNo }}</v-btn
			>
		</div>
		<v-alert
			v-if="end?.error || event.error || event.writeGap"
			type="warning"
			variant="tonal"
			density="compact"
			class="mb-3"
			>{{ end?.error || event.error || '存在未持久化事件' }}</v-alert
		>
		<dl>
			<template v-for="[key, value] in fields" :key="key"
				><dt>{{ key }}</dt>
				<dd>{{ value ?? '—' }}</dd></template
			>
		</dl>
		<div
			v-if="usage || nodeStats"
			class="d-flex flex-wrap ga-3 rounded-lg pa-3 mt-3 bg-grey-lighten-5 text-body-2"
		>
			<span v-for="[label, value] in amounts" :key="label"
				>{{ label }} <strong>{{ numberText(value) }}</strong></span
			>
			<span class="text-caption text-medium-emphasis"
				>{{
					usage?.status ??
					(nodeStats?.missingUsage ? '节点汇总 · 部分用量缺失' : '节点汇总')
				}}
				· Token</span
			>
		</div>
		<h3 class="text-subtitle-2 my-3">输入与输出</h3>
		<template v-for="item in refs" :key="item.label">
			<PayloadViewer
				v-if="item.ref"
				:run="tree.run.runId"
				:payload="item.ref"
				:label="item.label"
			/>
		</template>
		<span
			v-if="!refs.some((item) => item.ref)"
			class="text-caption text-medium-emphasis"
			>该事件没有正文引用</span
		>
		<template v-if="links.length">
			<h3 class="text-subtitle-2 my-3">关联交互</h3>
			<v-list density="compact" class="border rounded-lg">
				<v-list-item
					v-for="r in links"
					:key="r.start.eventId"
					append-icon="mdi-chevron-right"
					@click="emit('select', r.start)"
				>
					<v-list-item-title class="text-body-2"
						>#{{ r.start.sequenceNo }}
						{{ title(r.start, r) }}</v-list-item-title
					>
					<v-list-item-subtitle
						>{{ r.end?.status || r.start.status }} ·
						{{ duration(r.end?.durationNs) }}</v-list-item-subtitle
					>
				</v-list-item>
			</v-list>
		</template>
	</div>
</template>
<script setup lang="ts">
import type { RunEvent, RunTree, Metrics } from '~/types/agent-run';
import { duration, when, title, related, numberText } from '~/utils/runArchive';
const { tree, event, metrics } = defineProps<{
	tree: RunTree;
	event: RunEvent;
	metrics: Metrics[];
}>();
const emit = defineEmits<{ select: [event: RunEvent] }>();
const row = tree.rows.find(
	(r) => r.start.eventId === event.eventId || r.end?.eventId === event.eventId,
);
const start = row?.start ?? event,
	end = row?.end;
// events 和 rows 经 JSON 反序列化后没有共享对象引用。
const paired = event.eventId === start.eventId ? end : start;
const parent = tree.events.find((e) => e.eventId === event.parentEventId);
const node = start.node;
const nodeStats =
	row?.kind === 'node' && node
		? metrics.find((m) => m.key.endsWith('/' + node.nodeExecutionId))
		: undefined;
const usage = row?.usage;
const amounts = [
	['输入', (usage ?? nodeStats)?.input],
	['输出', (usage ?? nodeStats)?.output],
	['缓存', (usage ?? nodeStats)?.cached],
	['总计', (usage ?? nodeStats)?.total],
] as const;
const link = start.interaction,
	finish = end?.interaction;
const fields: Array<[string, unknown]> = [
	['Execution ID', event.executionId],
	['Trace ID', event.traceId],
	['Event ID', event.eventId],
	['开始', when(start.startTime)],
	['结束', when((end ?? event).endTime)],
	['耗时', duration((end ?? event).durationNs)],
];
if (node)
	fields.push(
		['所属节点', node.nodeName],
		['节点实例', node.nodeExecutionId],
		['节点次数', node.attempt],
		['父节点', node.parentNodeExecutionId ?? node.parentNodeId],
	);
if (link) {
	const call = tree.rows.find(
		(r) =>
			r.kind === 'model' &&
			r.start.interaction?.modelCallId === link.modelCallId,
	);
	const receiver = tree.rows.find(
		(r) =>
			r.kind === 'model' &&
			r.start.interaction?.modelCallId === link.receiverCallId,
	);
	if (call)
		fields.push([
			'模型调用事件',
			'#' + call.start.sequenceNo + '（独立轮次号未提供）',
		]);
	if (receiver) fields.push(['回传目标', '#' + receiver.start.sequenceNo]);
	fields.push(
		['模型', row?.model],
		['提供商', row?.provider],
		['模型调用 ID', link.modelCallId],
		['请求尝试 ID', link.modelAttemptId],
		['调用来源', row?.source],
		['操作', row?.operation],
	);
	if (row?.kind === 'attempt')
		fields.push(
			['请求尝试', link.attemptNo],
			['HTTP 状态', finish?.httpStatus ?? link.httpStatus],
			['Temperature', row.temperature],
			['最大 Token', row.maxTokens],
		);
	if (link.toolCallId || row?.tool)
		fields.push(
			['工具', row?.tool],
			['工具调用 ID', link.toolCallId],
			['执行 ID', link.toolExecutionId],
			['接收调用 ID', finish?.receiverCallId ?? link.receiverCallId],
			['尝试', link.attemptNo || null],
		);
	fields.push(['结果', finish?.outcome ?? link.outcome]);
}
const names: Record<string, string[]> = {
	node: ['节点输入', '节点自身输出'],
	attempt: ['请求参数与消息', '模型响应与用量'],
	model: ['调用配置', '调用结果'],
	tool: ['工具提议与原始参数', '提议记录'],
	execution: ['执行参数', '转换后的执行结果'],
	delivery: ['回传内容', '回传结果'],
};
const labels = names[row?.kind ?? ''] ?? ['输入', '输出'];
const refs = [
	{ label: labels[0]!, ref: start.input },
	{ label: labels[1]!, ref: (end ?? start).output },
	{ label: '合并后的状态', ref: event.mergedState },
];
if (start.output && end)
	refs.push({ label: '起始事件输出', ref: start.output });
if (end?.input) refs.push({ label: '终止事件输入', ref: end.input });
if (row?.kind === 'execution' && link?.toolExecutionId) {
	for (const other of tree.events.filter(
		(e) => e.interaction?.toolExecutionId === link.toolExecutionId,
	)) {
		if (other.type === 'TOOL_RAW_RESULT')
			refs.push({ label: '工具原始结果', ref: other.output });
		if (other.type === 'TOOL_BUSINESS_ENTERED')
			refs.push({ label: '解析后的参数', ref: other.input });
	}
}
if (row?.kind === 'tool' && link?.toolCallId) {
	for (const e of tree.events.filter(
		(e) =>
			e.type === 'TOOL_ARGUMENTS_PARSED' &&
			e.interaction?.toolCallId === link.toolCallId,
	)) {
		refs.push({ label: '参数解析结果 #' + e.sequenceNo, ref: e.output });
	}
}
const links = related(tree, start);
</script>
<style scoped>
.details {
	max-height: clamp(380px, calc(100vh - 465px), 840px);
	overflow: auto;
	overflow-wrap: anywhere;
}
dl {
	display: grid;
	grid-template-columns: 110px 1fr;
	gap: 6px;
	font-size: 13px;
}
dt {
	color: #64748b;
}
dd {
	min-width: 0;
	overflow-wrap: anywhere;
	font-variant-numeric: tabular-nums;
}
</style>
