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
	<template v-if="data.totals">
		<div class="metrics mb-5">
			<v-card
				v-for="card in cards"
				:key="card.label"
				variant="flat"
				border
				class="rounded-lg pa-4"
			>
				<div
					class="d-flex align-center justify-space-between text-body-2 text-medium-emphasis"
				>
					{{ card.label
					}}<v-avatar size="32" :color="card.color" variant="tonal"
						><v-icon size="18">{{ card.icon }}</v-icon></v-avatar
					>
				</div>
				<div class="text-h5 font-weight-bold my-2 run-value">
					{{ card.value }}
				</div>
				<div class="text-caption text-medium-emphasis">{{ card.note }}</div>
			</v-card>
		</div>
		<v-card variant="flat" border class="rounded-lg pa-5 mb-5">
			<div class="d-flex align-center ga-2 flex-wrap">
				<h2 class="text-subtitle-1 font-weight-bold">运行趋势</h2>
				<span class="text-caption text-medium-emphasis"
					>UTC · 每 {{ data.bucketDays }} 天 · 仅显示有记录的时段</span
				>
				<v-spacer />
				<v-btn-toggle
					v-model="mode"
					mandatory
					density="compact"
					divided
					border
					rounded="lg"
					color="primary"
					variant="text"
				>
					<v-btn value="runs" size="small">运行与成功率</v-btn
					><v-btn value="tokens" size="small">Token 用量</v-btn>
				</v-btn-toggle>
			</div>
			<div
				v-if="available"
				ref="chartEl"
				class="chart"
				role="img"
				:aria-label="
					mode === 'runs' ? '运行次数和成功率' : '输入、输出和缓存 Token'
				"
			/>
			<div
				v-else
				class="chart d-flex align-center justify-center text-medium-emphasis"
			>
				该时段暂无可用趋势数据
			</div>
			<div class="d-flex ga-6 flex-wrap text-body-2 border-t pt-4">
				<span
					v-for="item in tokens"
					:key="item.label"
					class="text-medium-emphasis"
					>{{ item.label }}
					<strong class="text-slate-900">{{
						numberText(item.value)
					}}</strong></span
				>
				<span class="text-caption text-medium-emphasis"
					>缓存为输入子集 · 缺失总用量 {{ data.totals.missingUsage }} 次</span
				>
			</div>
		</v-card>
		<v-card variant="flat" border class="rounded-lg">
			<v-tabs v-model="group" color="primary" density="comfortable">
				<v-tab value="models">模型用量</v-tab
				><v-tab value="nodes">节点用量</v-tab
				><v-tab value="tools">工具执行</v-tab>
			</v-tabs>
			<v-table v-if="data[group].length" density="comfortable">
				<thead>
					<tr>
						<th>
							模式 / 工作流 /
							{{
								group === 'models'
									? '来源 / 供应商 / 模型'
									: group === 'nodes'
										? '节点'
										: '工具'
							}}
						</th>
						<th v-for="column in columns" :key="column[0]">{{ column[1] }}</th>
						<th>平均耗时</th>
					</tr>
				</thead>
				<tbody>
					<tr v-for="row in data[group]" :key="row.key">
						<td>{{ row.key }}</td>
						<td v-for="column in columns" :key="column[0]">
							{{ numberText(row[column[0]]) }}
						</td>
						<td>{{ duration(row.averageNs) }}</td>
					</tr>
				</tbody>
			</v-table>
			<div v-else class="text-body-2 text-medium-emphasis pa-6 text-center">
				此范围未记录相关交互
			</div>
		</v-card>
		<p class="text-caption text-medium-emphasis mt-3">
			按匹配的整次运行统计，每类最多显示 200
			组。成功率以全部匹配运行为分母。用量仅汇总供应商已返回的字段，未采集或未知显示
			—，无估算。调用计数只反映已记录的事件。
		</p>
	</template>
</template>
<script setup lang="ts">
import type { Overview } from '~/types/agent-run';
import { duration, rate, numberText } from '~/utils/runArchive';
import { init, use, type ECharts } from 'echarts/core';
import { BarChart, LineChart } from 'echarts/charts';
import {
	GridComponent,
	LegendComponent,
	TooltipComponent,
} from 'echarts/components';
import { CanvasRenderer } from 'echarts/renderers';
use([
	BarChart,
	LineChart,
	GridComponent,
	LegendComponent,
	TooltipComponent,
	CanvasRenderer,
]);
const { data } = defineProps<{ data: Overview }>();
const cards = computed(() => {
	const t = data.totals!;
	const s = data.statuses;
	return [
		{
			label: '运行总数',
			value: numberText(t.runs),
			icon: 'mdi-play-circle-outline',
			color: 'primary',
			note: '完成 ' + t.completed + ' · 取消 ' + t.cancelled,
		},
		{
			label: '成功率',
			value: rate(t.completed, t.runs),
			icon: 'mdi-check-circle-outline',
			color: 'success',
			note:
				'失败 ' +
				(s.FAILED ?? 0) +
				' · 中断 ' +
				(s.INTERRUPTED ?? 0) +
				' · 超时 ' +
				(s.TIMED_OUT ?? 0),
		},
		{
			label: '平均运行耗时',
			value: duration(t.averageNs),
			icon: 'mdi-clock-outline',
			color: 'info',
			note: 'P50 ' + duration(t.p50Ns) + ' · P95 ' + duration(t.p95Ns),
		},
		{
			label: '模型调用',
			value: numberText(t.modelCalls),
			icon: 'mdi-robot-outline',
			color: 'primary',
			note: 'HTTP ' + t.attempts + ' · 工具执行 ' + t.executions + ' 次',
		},
	];
});
const tokens = computed(() => [
	{ label: '输入 Token', value: data.totals?.input },
	{ label: '输出 Token', value: data.totals?.output },
	{ label: '缓存命中', value: data.totals?.cached },
]);
const group = ref<'models' | 'nodes' | 'tools'>('models');
const columns = computed(() =>
	group.value === 'tools'
		? ([
				['proposals', '提议'],
				['executions', '执行'],
				['toolSuccess', '成功'],
				['toolFailures', '失败'],
				['rejected', '拒绝'],
				['delivered', '已回传'],
			] as const)
		: ([
				['modelCalls', '模型调用'],
				['attempts', 'HTTP'],
				['input', '输入'],
				['output', '输出'],
				['total', '总 Token'],
				['cached', '缓存命中'],
			] as const),
);
const mode = ref('runs');
const chartEl = ref<HTMLElement>();
const available = computed(() =>
	data.trend.some(
		(row) =>
			mode.value === 'runs' ||
			row.input != null ||
			row.output != null ||
			row.cached != null,
	),
);
let chart: ECharts | undefined;
const observer = new ResizeObserver(() => chart?.resize());
function render() {
	if (!chartEl.value) return;
	const rows = data.trend;
	const runs = mode.value === 'runs';
	const axis = {
		type: 'value' as const,
		splitLine: { lineStyle: { color: '#eef2f7' } },
		minInterval: 1,
	};
	chart?.setOption(
		{
			color: ['#1867c0', '#22a589', '#90a4ae'],
			grid: { top: 52, left: 60, right: 56, bottom: 32 },
			tooltip: { trigger: 'axis', renderMode: 'richText' },
			legend: { top: 6, left: 0, icon: 'circle', itemWidth: 9, itemHeight: 9 },
			xAxis: {
				type: 'category',
				data: rows.map((r) => r.key),
				axisTick: { show: false },
				axisLine: { lineStyle: { color: '#e2e8f0' } },
				axisLabel: { color: '#64748b' },
			},
			yAxis: runs
				? [
						axis,
						{
							type: 'value',
							min: 0,
							max: 100,
							axisLabel: { formatter: '{value}%' },
							splitLine: { show: false },
						},
					]
				: [axis],
			series: runs
				? [
						{
							name: '运行次数',
							type: 'bar',
							barMaxWidth: 42,
							itemStyle: { borderRadius: [4, 4, 0, 0] },
							data: rows.map((r) => r.runs),
						},
						{
							name: '成功率 (%)',
							type: 'line',
							symbolSize: 9,
							yAxisIndex: 1,
							data: rows.map((r) =>
								Number(((r.completed / r.runs) * 100).toFixed(1)),
							),
						},
					]
				: (['input', 'output', 'cached'] as const).map((key, i) => ({
						name: tokens.value[i]?.label,
						type: 'bar',
						barMaxWidth: 32,
						data: rows.map((r) => r[key]),
					})),
		},
		true,
	);
}
watch(chartEl, (el, _, cleanup) => {
	if (!el) return;
	chart = init(el);
	observer.observe(el);
	render();
	cleanup(() => {
		observer.disconnect();
		chart?.dispose();
		chart = undefined;
	});
});
watch([mode, () => data], render, { flush: 'post' });
</script>
<style scoped>
.metrics {
	display: grid;
	grid-template-columns: repeat(4, minmax(0, 1fr));
	gap: 16px;
}
.chart {
	height: 235px;
}
@media (max-width: 1160px) {
	.metrics {
		grid-template-columns: repeat(2, 1fr);
	}
}
@media (max-width: 520px) {
	.metrics {
		grid-template-columns: 1fr;
	}
}
</style>
