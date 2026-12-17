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
	<v-card variant="flat" border class="rounded-lg pa-4 mb-5">
		<form :class="['filters', { records }]" @submit.prevent="apply">
			<v-text-field
				v-if="records"
				v-model="form.run"
				label="完整 Run ID"
				density="compact"
				variant="outlined"
				hide-details
				clearable
			/>
			<v-select
				v-model="form.agent"
				label="智能体"
				:items="agentItems"
				hide-details
				clearable
				variant="outlined"
				density="compact"
			/>
			<v-select
				v-model="form.status"
				:items="states"
				label="运行状态"
				density="compact"
				hide-details
				variant="outlined"
				clearable
			/>
			<v-text-field
				v-model="form.model"
				label="模型全名"
				variant="outlined"
				density="compact"
				hide-details
				clearable
			/>
			<v-text-field
				v-model="form.from"
				label="开始时间（含）"
				type="datetime-local"
				variant="outlined"
				density="compact"
				hide-details
			/>
			<v-text-field
				v-model="form.until"
				label="结束时间（不含）"
				type="datetime-local"
				variant="outlined"
				density="compact"
				hide-details
			/>
			<div class="d-flex ga-2">
				<v-btn
					type="submit"
					color="primary"
					variant="flat"
					prepend-icon="mdi-magnify"
					:loading="busy"
					>查询</v-btn
				>
				<v-btn variant="text" @click="reset">重置</v-btn>
			</div>
		</form>
	</v-card>
	<v-progress-linear v-if="busy" indeterminate color="primary" />
	<v-alert v-else-if="error" variant="tonal" type="error"
		>{{ error }}
		<v-btn size="small" variant="text" @click="load">重试</v-btn></v-alert
	>
	<v-card
		v-else-if="empty"
		variant="flat"
		border
		class="rounded-lg py-14 text-center"
	>
		<v-icon size="42" color="grey-lighten-1">mdi-file-search-outline</v-icon>
		<h3 class="my-2 text-subtitle-1 font-weight-bold">暂无匹配的运行</h3>
		<span class="text-medium-emphasis text-body-2"
			>请检查筛选条件及后端运行采集开关。</span
		>
		<div>
			<v-btn variant="text" color="primary" class="mt-3" @click="reset"
				>清除筛选</v-btn
			>
		</div>
	</v-card>
	<RunOverview v-else-if="overview" :data="overview" />
	<template v-else-if="page">
		<v-alert v-if="downloadError" variant="tonal" type="error" class="mb-3">{{
			downloadError
		}}</v-alert>
		<v-card variant="flat" border class="rounded-lg">
			<div class="d-flex flex-wrap align-center ga-3 pa-4">
				<span class="text-subtitle-1 font-weight-bold">历史运行</span>
				<v-chip size="small">{{ page.total }} 条</v-chip>
				<v-spacer />
				<v-select
					v-model="sort"
					:items="sorts"
					max-width="160"
					density="compact"
					hide-details
					variant="outlined"
					@update:model-value="first"
				/>
				<v-menu
					><template #activator="{ props: menu }"
						><v-btn
							v-bind="menu"
							color="primary"
							prepend-icon="mdi-download-outline"
							:loading="exporting"
							>导出</v-btn
						></template
					>
					<v-list density="compact"
						><v-list-item
							title="当前页摘要 · JSONL"
							@click="download('summaries', params())" /><v-list-item
							title="筛选统计 · CSV（最多 200 组）"
							@click="download('run', { ...applied, limit: 200 })"
					/></v-list>
				</v-menu>
			</div>
			<v-table hover>
				<thead>
					<tr>
						<th>Run ID</th>
						<th>智能体</th>
						<th>开始时间</th>
						<th>耗时</th>
						<th>状态</th>
						<th>模型调用</th>
						<th>工具执行</th>
						<th>输入 Token</th>
						<th>输出 Token</th>
						<th />
					</tr>
				</thead>
				<tbody>
					<tr
						v-for="{ run, metrics: m } in page.items"
						:key="run.runId"
						:data-run="run.runId"
						@click="navigateTo(target(run.runId))"
					>
						<td>
							<NuxtLink
								:to="target(run.runId)"
								class="text-primary font-weight-medium"
								:title="run.runId"
								@click.stop
								>{{ run.runId.slice(0, 8) }}…</NuxtLink
							>
						</td>
						<td>{{ agentName(run.agent) }}</td>
						<td>{{ when(run.started) }}</td>
						<td>{{ duration(run.durationNs) }}</td>
						<td><RunStatusBadge :status="run.status" /></td>
						<td>{{ run.interactionCapture ? m.modelCalls : '—' }}</td>
						<td>{{ run.interactionCapture ? m.executions : '—' }}</td>
						<td>{{ numberText(m.input) }}</td>
						<td>
							{{ numberText(m.output)
							}}<v-icon
								v-if="m.missingUsage"
								title="存在缺失用量"
								size="14"
								color="warning"
								>mdi-alert-circle-outline</v-icon
							>
						</td>
						<td><v-icon size="18">mdi-chevron-right</v-icon></td>
					</tr>
				</tbody>
			</v-table>
			<div class="d-flex align-center flex-wrap justify-end ga-3 pa-3">
				<span class="text-caption text-medium-emphasis">每页</span>
				<v-select
					v-model="limit"
					max-width="85"
					:items="[10, 20, 50]"
					variant="outlined"
					density="compact"
					hide-details
					@update:model-value="first"
				/>
				<v-pagination
					v-model="current"
					:length="Math.ceil(page.total / limit)"
					:total-visible="5"
					density="comfortable"
					color="primary"
					@update:model-value="load"
				/>
			</div>
		</v-card>
	</template>
</template>
<script setup lang="ts">
import { useRunArchive, useRunDownload } from '~/composables/useRunArchive';
import {
	statuses,
	type Filters,
	type Overview,
	type RecordsPage,
} from '~/types/agent-run';
import { query, numberText, when, duration } from '~/utils/runArchive';
import { failureMessage } from '~/services/agentRuns';
const props = defineProps<{ records?: boolean }>();
const route = useRoute();
const { client, agents, agentName } = useRunArchive();
const { download, exporting, downloadError } = useRunDownload();
const agentItems = computed(() =>
	agents.value.map((a) => ({ title: a.name, value: String(a.id) })),
);
const states = Object.entries(statuses).map(([value, title]) => ({
	value,
	title,
}));
const sorts = [
	{ title: '最新开始', value: 'newest' },
	{ title: '最早开始', value: 'oldest' },
	{ title: '耗时最长', value: 'duration' },
	{ title: 'Token 最多', value: 'tokens' },
];
const form = ref<Filters>({
	agent: route.query.agentId ? String(route.query.agentId) : undefined,
	status: route.query.status ? String(route.query.status) : undefined,
	model: String(route.query.model || ''),
	from: String(route.query.from || ''),
	until: String(route.query.until || ''),
});
const applied = ref<Filters>({});
const busy = ref(false),
	error = ref(''),
	current = ref(1),
	limit = ref(10),
	sort = ref('newest');
const page = shallowRef<RecordsPage>(),
	overview = shallowRef<Overview>();
const empty = computed(() =>
	props.records ? page.value?.total === 0 : overview.value?.totals === null,
);
const params = () => ({
	...applied.value,
	offset: (current.value - 1) * limit.value,
	limit: limit.value,
	sort: sort.value,
});
const target = (id: string) => ({
	path: '/agent-runs/' + id,
	query: { agentId: applied.value.agent },
});
let generation = 0;
async function load() {
	const own = ++generation;
	busy.value = true;
	error.value = '';
	downloadError.value = '';
	try {
		if (props.records) {
			const result = await client.list(params());
			if (own === generation) page.value = result;
		} else {
			const result = await client.overview(applied.value);
			if (own === generation) overview.value = result;
		}
	} catch (e) {
		if (own === generation) error.value = failureMessage(e);
	} finally {
		if (own === generation) busy.value = false;
	}
}
function first() {
	current.value = 1;
	load();
}
function apply() {
	try {
		applied.value = query(form.value);
		first();
	} catch {
		generation++;
		busy.value = false;
		error.value = '请检查时间范围，结束时间须晚于开始时间。';
	}
}
function reset() {
	form.value = {};
	sort.value = 'newest';
	apply();
}
watch(
	() => route.query.agentId,
	(id) => {
		form.value.agent = id ? String(id) : undefined;
		apply();
	},
);
onMounted(apply);
</script>
<style scoped>
.filters {
	display: grid;
	gap: 14px;
	align-items: center;
	grid-template-columns: repeat(auto-fit, minmax(min(100%, 225px), 1fr));
}
.filters > * {
	min-width: 0;
}
@media (min-width: 1160px) {
	.filters {
		grid-template-columns: repeat(3, minmax(0, 1fr));
	}
}
@media (min-width: 1320px) {
	.filters.records {
		grid-template-columns: repeat(4, minmax(0, 1fr));
	}
}
@media (min-width: 1480px) {
	.filters:not(.records) {
		grid-template-columns: repeat(3, minmax(125px, 1fr)) repeat(2, 222px) auto;
	}
	.filters.records {
		grid-template-columns: repeat(4, 1fr);
	}
}
</style>
