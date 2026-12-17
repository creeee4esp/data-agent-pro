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
	<v-progress-linear v-if="busy" indeterminate color="primary" />
	<v-alert v-else-if="error" type="error" variant="tonal"
		>{{ error }}
		<v-btn size="small" variant="text" @click="load">重试</v-btn></v-alert
	>
	<template v-else-if="tree">
		<v-alert v-if="downloadError" variant="tonal" type="error" class="mb-3">{{
			downloadError
		}}</v-alert>
		<v-card variant="flat" border class="rounded-lg pa-5 mb-5">
			<div class="d-flex align-center ga-3 flex-wrap">
				<span class="text-h6">{{ agentName(tree.run.agent) }}</span
				><RunStatusBadge :status="tree.run.status" />
				<v-chip
					size="small"
					:color="tree.run.integrity === 'COMPLETE' ? 'success' : 'warning'"
					>归档 {{ tree.run.integrity }}</v-chip
				>
				<v-spacer />
				<v-btn
					variant="text"
					size="small"
					prepend-icon="mdi-refresh"
					@click="load"
					>刷新</v-btn
				>
				<v-btn
					color="primary"
					size="small"
					prepend-icon="mdi-download-outline"
					:loading="exporting"
					@click="download('events', { run: id })"
					>事件 JSONL</v-btn
				>
			</div>
			<div class="text-body-2 text-medium-emphasis mt-1 run-value">
				Run ID · {{ id }}
				<details class="mt-1">
					<summary class="text-primary" style="cursor: pointer">
						执行段与 Trace
					</summary>
					<div
						v-for="e in tree.events.filter(
							(e) => e.type === 'EXECUTION_STARTED',
						)"
						:key="e.eventId"
					>
						Execution ID · {{ e.executionId }} · Trace ID ·
						{{ e.traceId || '—' }}
					</div>
					<div>
						采集 {{ tree.run.collection || '—' }} · 持久化
						{{ tree.run.persistence || '—' }}
					</div>
				</details>
			</div>
			<div class="summary mt-4 pt-4 border-t">
				<div v-for="item in summary" :key="item[0]" class="run-value">
					<div class="text-caption text-medium-emphasis">{{ item[0] }}</div>
					<div class="text-body-2 font-weight-medium">{{ item[1] }}</div>
				</div>
			</div>
			<p
				v-if="tree.run.missingUsage || !tree.run.interactionCapture"
				class="text-caption text-warning mt-3"
			>
				{{
					!tree.run.interactionCapture
						? '没有完整的交互采集标记，未知用量不计为零。'
						: '部分用量缺失，仅显示已报告字段。'
				}}
			</p>
			<v-alert
				v-if="tree.issues.length"
				class="mt-3"
				type="warning"
				variant="tonal"
				density="compact"
				>{{ tree.issues.join(' · ') }}</v-alert
			>
		</v-card>
		<div v-if="tree.events.length" class="split">
			<v-card variant="flat" border class="rounded-lg">
				<div class="d-flex align-center ga-2 pa-4">
					<h2 class="text-subtitle-1 font-weight-bold">执行时间线</h2>
					<v-chip size="small">{{ tree.events.length }}</v-chip
					><v-spacer />
					<v-btn
						v-if="view === 'all'"
						size="small"
						color="primary"
						variant="text"
						@click="toggleAll"
						>{{ closed.size ? '全部展开' : '全部折叠' }}</v-btn
					>
				</div>
				<v-tabs v-model="view" density="compact" color="primary" grow>
					<v-tab
						v-for="[value, label] in views"
						:key="value"
						:value="value"
						size="small"
						>{{ label }}</v-tab
					>
				</v-tabs>
				<div ref="scroller" class="scroll custom-scrollbar border-t">
					<div
						v-for="{ event, row, depth, expandable } in entries"
						:key="event.eventId"
						class="entry"
						:class="{ chosen: selected?.eventId === event.eventId }"
						:style="{
							paddingLeft:
								(view === 'all' ? Math.min(depth, 6) * 10 : 0) + 6 + 'px',
						}"
					>
						<v-btn
							v-if="expandable && view === 'all'"
							:aria-label="
								closed.has(event.eventId) ? '展开子事件' : '折叠子事件'
							"
							:icon="
								closed.has(event.eventId)
									? 'mdi-chevron-right'
									: 'mdi-chevron-down'
							"
							variant="text"
							size="x-small"
							@click="toggle(event.eventId)"
						/>
						<span v-else class="spacer-dot"
							><v-icon
								size="10"
								:color="
									(row?.end || event).status === 'FAILED' ? 'error' : 'primary'
								"
								>mdi-circle</v-icon
							></span
						>
						<button
							:data-seq="event.sequenceNo"
							class="entry-button"
							@click="focus(event)"
						>
							<span class="entry-title">{{ title(event, row) }}</span>
							<span class="text-caption text-medium-emphasis"
								>#{{ event.sequenceNo }} ·
								{{
									statuses[(row?.end || event).status] ||
									(row?.end || event).status
								}}
								· {{ duration((row?.end || event).durationNs) }}
								<template v-if="attempt(event)">
									· 第 {{ attempt(event) }} 次</template
								></span
							>
						</button>
					</div>
					<div
						v-if="!entries.length"
						class="text-center text-medium-emphasis pa-8"
					>
						没有相关事件
					</div>
				</div>
			</v-card>
			<v-card variant="flat" border class="rounded-lg">
				<RunEventDetail
					v-if="selected"
					:key="selected.eventId"
					:event="selected"
					:tree="tree"
					:metrics="nodeMetrics"
					@select="focus($event, true)"
				/>
				<div v-else class="text-center text-medium-emphasis pa-8">
					暂无可查看的交互
				</div>
			</v-card>
		</div>
		<v-alert v-else type="info" variant="tonal"
			>此归档没有可展示的事件。</v-alert
		>
	</template>
</template>
<script setup lang="ts">
import { useRunArchive, useRunDownload } from '~/composables/useRunArchive';
import type { RunTree, RunEvent, Metrics } from '~/types/agent-run';
import { statuses } from '~/types/agent-run';
import {
	timeline,
	title,
	when,
	duration,
	numberText,
} from '~/utils/runArchive';
import { failureMessage } from '~/services/agentRuns';
const { id } = defineProps<{ id: string }>();
const { client, agentName } = useRunArchive();
const { download, exporting, downloadError } = useRunDownload();
const busy = ref(true),
	error = ref(''),
	tree = shallowRef<RunTree>(),
	selected = shallowRef<RunEvent>();
const nodeMetrics = shallowRef<Metrics[]>([]),
	total = shallowRef<Metrics>();
const closed = ref(new Set<string>()),
	scroller = ref<HTMLElement>();
const views = [
	['all', '全部'],
	['node', '节点'],
	['model', '模型'],
	['tool', '工具'],
] as const;
const view = ref('all');
const expandedTimeline = computed(() =>
	tree.value ? timeline(tree.value, new Set()) : [],
);
const entries = computed(() => {
	if (!tree.value) return [];
	const rows = view.value === 'all' && closed.value.size
		? timeline(tree.value, closed.value)
		: expandedTimeline.value;
	if (view.value === 'all') return rows;
	return rows.filter(
		({ row }) =>
			row &&
			(view.value === 'model'
				? ['model', 'attempt']
				: view.value === 'tool'
					? ['tool', 'execution', 'delivery']
					: ['node']
			).includes(row.kind),
	);
});
const summary = computed(() => {
	const run = tree.value!.run,
		m = total.value;
	const last = tree.value!.events.at(-1);
	return [
		['开始时间', when(run.started)],
		['结束时间', when(last?.type === 'EXECUTION_ENDED' ? last.endTime : null)],
		['总耗时', duration(run.durationNs)],
		[
			'模型 / HTTP',
			run.interactionCapture && m ? m.modelCalls + ' / ' + m.attempts : '—',
		],
		[
			'工具提议 / 执行',
			run.interactionCapture && m ? m.proposals + ' / ' + m.executions : '—',
		],
		['总 Token', numberText(run.tokens)],
		['输入 / 输出', numberText(m?.input) + ' / ' + numberText(m?.output)],
		['缓存命中', numberText(m?.cached)],
	] as const;
});
function attempt(e: RunEvent) {
	return e.interaction ? e.interaction.attemptNo : e.node?.attempt;
}
function toggle(key: string) {
	if (closed.value.has(key)) closed.value.delete(key);
	else closed.value.add(key);
}
function toggleAll() {
	closed.value = closed.value.size
		? new Set()
		: new Set(Object.keys(tree.value!.children));
}
function focus(event: RunEvent, reveal = false) {
	selected.value = event;
	if (reveal) {
		closed.value.clear();
		view.value = 'all';
		nextTick(() =>
			scroller.value
				?.querySelector('.chosen')
				?.scrollIntoView({ block: 'nearest' }),
		);
	}
}
watch(
	view,
	() => {
		if (
			!entries.value.some(
				(entry) => entry.event.eventId === selected.value?.eventId,
			)
		) {
			selected.value = entries.value[0]?.event;
		}
		if (scroller.value) scroller.value.scrollTop = 0;
	},
	{ flush: 'sync' },
);
async function load() {
	error.value = '';
	busy.value = true;
	try {
		const [data, nodeStats, record] = await Promise.all([
			client.tree(id),
			client.nodes(id),
			client.list({ run: id, limit: 1 }),
		]);
		tree.value = data;
		nodeMetrics.value = nodeStats;
		total.value = record.items[0]?.metrics;
		closed.value.clear();
		view.value = 'all';
		selected.value =
			data.events.find((e) => e.eventId === selected.value?.eventId) ??
			data.rows.find((r) => r.kind === 'node')?.start ??
			data.events[0];
	} catch (e) {
		error.value = failureMessage(e);
	} finally {
		busy.value = false;
	}
}
onMounted(load);
</script>
<style scoped>
.summary {
	display: grid;
	grid-template-columns: repeat(4, 1fr);
	gap: 12px;
}
.split {
	display: grid;
	grid-template-columns: minmax(340px, 37%) minmax(0, 1fr);
	gap: 18px;
	align-items: start;
}
.scroll {
	height: clamp(340px, calc(100vh - 520px), 780px);
	overflow: auto;
}
.entry {
	display: flex;
	align-items: center;
	padding-right: 10px;
	border-left: 3px solid transparent;
}
.entry:hover {
	background: #f8fafc;
}
.chosen,
.chosen:hover {
	background: #eff6ff;
	border-color: rgb(var(--v-theme-primary));
}
.spacer-dot {
	width: 32px;
	flex: none;
	text-align: center;
}
.entry-button {
	flex: 1;
	min-width: 0;
	text-align: left;
	display: grid;
	padding: 10px 0;
	border-bottom: 1px solid #edf1f5;
}
.entry-title {
	overflow-wrap: anywhere;
	font-size: 14px;
	font-weight: 500;
}
@media (max-width: 1050px) {
	.split {
		grid-template-columns: 100%;
	}
	.summary {
		grid-template-columns: repeat(2, 1fr);
	}
}
</style>
