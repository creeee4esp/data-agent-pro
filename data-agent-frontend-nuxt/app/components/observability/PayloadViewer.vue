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
	<v-card variant="flat" border class="rounded-lg mb-3">
		<div class="pa-3 d-flex align-center flex-wrap ga-2">
			<strong class="text-body-2 font-weight-bold">{{ label }}</strong>
			<v-chip
				size="x-small"
				variant="tonal"
				:color="payload.status === 'COMPLETE' ? 'success' : 'warning'"
				>{{ states[payload.status] ?? payload.status }}</v-chip
			>
			<span class="text-caption">{{ numberText(payload.bytes) }} B</span
			><v-spacer />
			<v-btn
				v-if="raw !== undefined"
				size="small"
				variant="text"
				prepend-icon="mdi-content-copy"
				@click="copy"
				>{{ copyLabel }}</v-btn
			>
			<v-btn
				v-if="payload.id"
				size="small"
				color="primary"
				variant="text"
				:loading="loading"
				@click="toggle"
				>{{ open ? '收起' : '查看正文' }}</v-btn
			>
		</div>
		<div class="px-3 pb-3 text-caption text-medium-emphasis run-value">
			<div v-if="payload.sha256">SHA-256 · {{ payload.sha256 }}</div>
			<span v-if="payload.reason">{{ payload.reason }}</span>
			<span v-if="payload.policyVersion"
				>脱敏策略 {{ payload.policyVersion }} ·
			</span>
			<span>{{
				payload.omissions?.length
					? '省略 ' + payload.omissions.join('、')
					: payload.omissions
						? '无记录的省略项'
						: '省略项未知'
			}}</span>
			· 截断标记未提供
			<span v-if="raw !== undefined && payload.sha256" class="text-success">
				· SHA-256 校验通过</span
			>
		</div>
		<v-alert v-if="error" type="error" variant="tonal" density="compact">{{
			error
		}}</v-alert>
		<div v-if="open && raw !== undefined" class="border-t pa-3">
			<v-btn-toggle
				v-model="mode"
				density="compact"
				mandatory
				variant="text"
				color="primary"
			>
				<v-btn value="structured" size="small">结构化</v-btn
				><v-btn value="raw" size="small">原文</v-btn>
			</v-btn-toggle>
			<div class="body-panel custom-scrollbar">
				<pre v-if="mode === 'raw'">{{ raw }}</pre>
				<JsonBranch v-else :value="parsed" name="JSON" :depth="0" />
			</div>
		</div>
	</v-card>
</template>
<script setup lang="ts">
import { useRunArchive } from '~/composables/useRunArchive';
import type { Reference } from '~/types/agent-run';
import { numberText } from '~/utils/runArchive';
import { failureMessage } from '~/services/agentRuns';
const { payload, run } = defineProps<{
	payload: Reference;
	label: string;
	run: string;
}>();
const { client } = useRunArchive();
const states: Record<string, string> = {
	COMPLETE: '完整',
	REDACTED: '已脱敏',
	PARTIAL: '部分',
	FAILED: '失败',
	NOT_COLLECTED: '未采集',
};
const loading = ref(false),
	open = ref(false),
	error = ref(''),
	mode = ref('structured'),
	copyLabel = ref('复制');
const raw = shallowRef<string>(),
	parsed = shallowRef<unknown>();
async function toggle() {
	if (!payload.id) return;
	if (raw.value !== undefined) {
		open.value = !open.value;
		return;
	}
	loading.value = true;
	error.value = '';
	try {
		const text = await client.payload(run, payload.id);
		if (payload.sha256) {
			const digest = await crypto.subtle.digest(
				'SHA-256',
				new TextEncoder().encode(text),
			);
			if (
				Array.from(new Uint8Array(digest), (x) =>
					x.toString(16).padStart(2, '0'),
				).join('') !== payload.sha256
			) {
				error.value = '正文校验失败，已拒绝展示';
				return;
			}
		}
		parsed.value = JSON.parse(text);
		raw.value = text;
		open.value = true;
	} catch (e) {
		error.value = failureMessage(e);
	} finally {
		loading.value = false;
	}
}
async function copy() {
	try {
		await navigator.clipboard.writeText(raw.value!);
		copyLabel.value = '已复制';
	} catch {
		copyLabel.value = '复制失败';
	}
}
</script>
<style scoped>
.body-panel {
	max-height: 420px;
	overflow: auto;
	font:
		13px/1.7 Consolas,
		monospace;
	background: #f8fafc;
	border-radius: 6px;
	padding: 12px;
	margin-top: 8px;
	white-space: pre-wrap;
	overflow-wrap: anywhere;
}
pre {
	white-space: pre-wrap;
}
</style>
