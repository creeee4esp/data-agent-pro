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
	<details
		v-if="entries"
		:open="depth === 0"
		@toggle="expanded = ($event.target as HTMLDetailsElement).open"
	>
		<summary style="cursor: pointer; color: #1867c0">
			{{ name }} {{ Array.isArray(value) ? '[' : '{' }}{{ entries.length
			}}{{ Array.isArray(value) ? ']' : '}' }}
		</summary>
		<div v-if="expanded" class="pl-3 border-s">
			<JsonBranch
				v-for="[key, child] in entries.slice(0, limit)"
				:key="key"
				:name="key"
				:value="child"
				:depth="depth + 1"
			/>
			<v-btn
				v-if="entries.length > limit"
				size="small"
				variant="text"
				@click="limit += 50"
				>再显示 50 项</v-btn
			>
		</div>
	</details>
	<div v-else>
		<strong>{{ name }}</strong
		>: {{ typeof value === 'string' ? value : JSON.stringify(value) }}
	</div>
</template>
<script setup lang="ts">
const { value, depth } = defineProps<{
	name: string;
	value: unknown;
	depth: number;
}>();
const expanded = ref(depth === 0),
	limit = ref(50);
const entries = computed(() =>
	value !== null && typeof value === 'object' ? Object.entries(value) : null,
);
</script>
