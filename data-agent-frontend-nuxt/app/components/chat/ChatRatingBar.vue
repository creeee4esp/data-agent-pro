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
	<div v-if="view !== 'hidden'" class="rating-bar">
		<!-- 已打分：收起，只显示星级 -->
		<template v-if="view === 'collapsed'">
			<span class="rating-label">已评分</span>
			<v-rating
				:model-value="store.rating?.score ?? 0"
				readonly
				density="compact"
				size="small"
				color="amber-darken-2"
				active-color="amber-darken-2"
			/>
			<v-btn variant="text" size="small" color="primary" @click="store.setRatingCollapsed(false)">
				修改
			</v-btn>
		</template>

		<!-- 未打分，或者展开改分 -->
		<template v-else>
			<span class="rating-label">这次回答怎么样？</span>
			<v-rating
				:model-value="store.rating?.score ?? 0"
				:disabled="submitting"
				hover
				density="compact"
				size="small"
				color="grey-lighten-1"
				active-color="amber-darken-2"
				@update:model-value="submit"
			/>
			<v-btn
				v-if="view === 'editing'"
				variant="text"
				size="small"
				:disabled="submitting"
				@click="store.setRatingCollapsed(true)"
			>
				取消
			</v-btn>
			<v-btn
				v-else
				icon="mdi-close"
				variant="text"
				size="x-small"
				:disabled="submitting"
				aria-label="关闭"
				@click="store.dismissRating()"
			/>
		</template>

		<span v-if="store.ratingError" class="rating-error">{{ store.ratingError }}</span>
	</div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue';
import { useChatStore } from '~/stores/chat';
import { ratingView } from '~/utils/rating';

const store = useChatStore();
const submitting = ref(false);

/** 运行中、暂停中、等待审批时不显示 */
const view = computed(() =>
	ratingView(store.rating, store.isStreaming || !!store.paused || store.showHumanFeedback),
);

async function submit(value: number | string) {
	const score = Number(value);
	if (!Number.isInteger(score) || score < 1 || score > 5) return;
	submitting.value = true;
	try {
		await store.submitRating(score);
	} finally {
		submitting.value = false;
	}
}
</script>

<style scoped>
.rating-bar {
	display: flex;
	align-items: center;
	gap: 8px;
	margin-left: 44px;
	font-size: 13px;
	color: #475569;
}

.rating-label {
	white-space: nowrap;
}

.rating-error {
	color: #b91c1c;
	font-size: 12.5px;
}
</style>
