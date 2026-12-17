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
	<section class="page-shell run-shell">
		<header
			class="d-flex align-center justify-space-between flex-wrap ga-3 mb-6"
		>
			<div>
				<h1 class="text-h4 font-weight-bold mb-1 text-slate-900">
					{{ title }}
				</h1>
				<p class="text-body-2 text-medium-emphasis">{{ description }}</p>
			</div>
			<div class="d-flex flex-wrap ga-2 align-center">
				<slot name="actions" />
			</div>
		</header>
		<v-tabs
			v-if="enabled"
			:model-value="route.path === '/agent-runs' ? 'overview' : 'records'"
			color="primary"
			class="mb-5 border-b"
			density="comfortable"
		>
			<v-tab value="overview" @click="openPage('/agent-runs')">运行总览</v-tab>
			<v-tab value="records" @click="openPage('/agent-runs/records')">历史运行</v-tab>
		</v-tabs>
		<v-alert v-if="!enabled" variant="tonal" type="info"
			>运行观测未开启，请联系管理员。</v-alert
		>
		<slot v-else />
	</section>
</template>
<script setup lang="ts">
import { useRunArchive } from '~/composables/useRunArchive';
defineProps<{ title: string; description: string }>();
const { enabled } = useRunArchive();
const route = useRoute();
function openPage(path: string) {
	if (route.path !== path) return navigateTo({ path, query: route.query });
}
</script>
<style>
.run-shell {
	color: #1e293b;
	min-width: 0;
}
.run-shell .v-card {
	border-color: #e2e8f0;
}
.run-shell .run-value {
	font-variant-numeric: tabular-nums;
	overflow-wrap: anywhere;
}
.run-shell .v-table th {
	color: #64748b;
	background: #f8fafc !important;
	font-size: 13px;
	white-space: nowrap;
}
.run-shell .v-table td {
	font-variant-numeric: tabular-nums;
	font-size: 13px;
	white-space: nowrap;
}
.run-shell .v-table tbody tr[data-run] {
	cursor: pointer;
}
.run-shell .v-table tbody tr[data-run]:hover {
	background: #f1f5f9;
}
@media (max-width: 1200px) {
	.page-shell.run-shell {
		padding: 20px;
	}
}
</style>
