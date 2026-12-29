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

<template>
	<div class="input-area">
		<!-- Textarea -->
		<div class="textarea-wrap">
			<textarea
				ref="textareaRef"
				v-model="inputText"
				class="chat-textarea"
				:disabled="store.isStreaming || store.showHumanFeedback"
				placeholder="输入你的数据问题，例如：上个月各品类的销售额是多少？"
				rows="3"
				@keydown.enter.exact.prevent="handleSend"
				@input="autoResize"
			/>
		</div>

		<div class="action-bar">
			<div class="action-bar-left">
				<div class="status-chips">
					<!-- Datasource selector -->
					<div class="ds-chip-wrap" @click.stop>
						<div
							class="status-chip status-chip--ds"
							role="button"
							tabindex="0"
							@keydown.enter="toggleDsMenu"
							:class="{ disabled: store.isStreaming }"
							@click="toggleDsMenu"
						>
							<v-icon size="16" color="#5264de">mdi-database-outline</v-icon>
							<span>{{ store.activeDatasource?.name || '选择数据库' }}</span>
							<v-icon size="13" color="#94a3b8">{{
								showDsMenu ? 'mdi-chevron-up' : 'mdi-chevron-down'
							}}</v-icon>
						</div>
						<div v-if="showDsMenu" class="chip-dropdown">
							<NuxtLink
								class="chip-dropdown-item"
								v-if="!store.allDatasources.length"
								:to="{
									path: '/system/data-sources',
									query: { agentId: store.currentAgentId },
								}"
								>配置数据连接
								<v-icon size="16">mdi-arrow-right</v-icon></NuxtLink
							>
							<div
								v-for="ds in store.allDatasources"
								:key="ds.id"
								class="chip-dropdown-item"
								:class="{ active: store.activeDatasource?.id === ds.id }"
								@click="selectDs(ds)"
							>
								<span class="item-name">{{ ds.name }}</span>
								<span class="item-tag">{{ ds.type?.toUpperCase() }}</span>
							</div>
						</div>
					</div>

					<!-- Model selector -->
					<div class="ds-chip-wrap" @click.stop>
						<div
							class="status-chip status-chip--model"
							role="button"
							tabindex="0"
							@keydown.enter="toggleModelMenu"
							:class="{ disabled: store.isStreaming }"
							@click="toggleModelMenu"
						>
							<v-icon size="16" color="#7954ea">mdi-cube-outline</v-icon>
							<span>{{
								store.activeModelConfig?.modelName || '选择模型'
							}}</span>
							<v-icon size="13" color="#94a3b8">{{
								showModelMenu ? 'mdi-chevron-up' : 'mdi-chevron-down'
							}}</v-icon>
						</div>
						<div v-if="showModelMenu" class="chip-dropdown">
							<NuxtLink
								class="chip-dropdown-item"
								v-if="!store.chatModels.length"
								:to="{
									path: '/system/model-config',
									query: { agentId: store.currentAgentId },
								}"
								>配置对话模型
								<v-icon size="16">mdi-arrow-right</v-icon></NuxtLink
							>
							<div
								v-for="m in store.chatModels"
								:key="m.id"
								class="chip-dropdown-item"
								:class="{ active: store.activeModelConfig?.id === m.id }"
								@click="selectModel(m)"
							>
								<span class="item-name">{{ m.modelName }}</span>
								<span class="item-tag">{{ m.provider }}</span>
							</div>
						</div>
					</div>
				</div>
				<v-menu :close-on-content-click="false" location="top" :offset="8">
					<template #activator="{ props }"
						><button
							class="settings"
							aria-label="分析选项"
							title="分析选项"
							:class="{ on: enabledOptions }"
							v-bind="props"
						>
							<v-icon size="17">mdi-tune-variant</v-icon><span>分析选项</span
							><b v-if="enabledOptions">{{ enabledOptions }}</b>
						</button></template
					>
					<div class="extra-options">
						<label
							class="option-chip"
							:class="{ active: store.requestOptions.humanFeedback }"
						>
							<input
								v-model="store.requestOptions.humanFeedback"
								type="checkbox"
								:disabled="store.requestOptions.nl2sqlOnly || store.isStreaming"
								class="hidden-checkbox"
							/>
							<v-icon size="17">mdi-account-check-outline</v-icon>
							人工审批计划
						</label>
						<label
							class="option-chip"
							:class="{ active: store.requestOptions.nl2sqlOnly }"
						>
							<input
								v-model="store.requestOptions.nl2sqlOnly"
								type="checkbox"
								:disabled="store.isStreaming"
								class="hidden-checkbox"
								@change="onNl2sqlChange"
							/>
							<v-icon size="17">mdi-database-search-outline</v-icon>
							仅生成 SQL
						</label>
						<label
							class="option-chip"
							:class="{ active: store.requestOptions.showSqlResults }"
						>
							<input
								v-model="store.requestOptions.showSqlResults"
								type="checkbox"
								:disabled="store.isStreaming"
								class="hidden-checkbox"
							/>
							<v-icon size="17">mdi-table-eye</v-icon>
							显示 SQL 结果
						</label>
					</div>
				</v-menu>
			</div>
			<div class="action-bar-right">
				<v-btn
					v-if="store.isStreaming && !store.showHumanFeedback"
					class="pause-btn"
					:disabled="store.isPausing"
					@click="handlePause"
				>
					<v-icon size="16">mdi-pause</v-icon>
					{{ store.isPausing ? '暂停中…' : '暂停' }}
				</v-btn>
				<v-btn
					v-if="!store.isStreaming"
					class="send-btn"
					aria-label="发送"
					title="发送 (Enter)"
					:disabled="!inputText.trim() || store.showHumanFeedback"
					@click="handleSend"
				>
					<v-icon size="22">mdi-arrow-up</v-icon>
				</v-btn>
				<v-btn v-else class="stop-btn" @click="handleStop">
					<v-icon size="16" color="white">mdi-stop</v-icon>
					停止
				</v-btn>
			</div>
		</div>
		<div v-if="store.pauseNotice && !store.paused" class="pause-notice">
			{{ store.pauseNotice }}
		</div>

		<!-- Paused panel -->
		<Transition name="slide-up">
			<div v-if="store.paused" class="paused-panel">
				<div class="feedback-header paused-header">
					<v-icon color="primary" size="16" class="mr-1"
						>mdi-pause-circle-outline</v-icon
					>
					<span>已暂停：停在「{{ pausedNodeLabel(store.paused.node) }}」</span>
				</div>
				<textarea
					v-model="store.steerContent"
					class="feedback-textarea paused-textarea"
					rows="2"
					:maxlength="MAX_STEER_TEXT_LENGTH"
					placeholder="补充你的要求，例如：销售额要扣掉退款（可留空直接继续）"
				/>
				<div class="feedback-actions">
					<v-btn
						class="feedback-btn feedback-btn--resume"
						@click="handleResume"
					>
						<v-icon size="14" class="mr-1">mdi-play</v-icon>继续
					</v-btn>
					<v-btn
						class="feedback-btn feedback-btn--reject"
						@click="handleAbandon"
					>
						<v-icon size="14" class="mr-1">mdi-close</v-icon>放弃
					</v-btn>
				</div>
			</div>
		</Transition>

		<!-- Human Feedback Panel -->
		<Transition name="slide-up">
			<div v-if="store.showHumanFeedback" class="human-feedback-panel">
				<div class="feedback-header">
					<v-icon color="warning" size="16" class="mr-1"
						>mdi-account-question-outline</v-icon
					>
					<span>请确认执行计划</span>
				</div>
				<textarea
					v-model="store.feedbackContent"
					class="feedback-textarea"
					rows="2"
					placeholder="输入您的反馈意见（留空表示接受计划）"
				/>
				<div class="feedback-actions">
					<v-btn
						class="feedback-btn feedback-btn--accept"
						@click="store.submitFeedback(false, store.feedbackContent)"
					>
						<v-icon size="14" class="mr-1">mdi-check</v-icon>接受计划
					</v-btn>
					<v-btn
						class="feedback-btn feedback-btn--reject"
						@click="store.submitFeedback(true, store.feedbackContent)"
					>
						<v-icon size="14" class="mr-1">mdi-close</v-icon>拒绝重规划
					</v-btn>
				</div>
			</div>
		</Transition>
	</div>
</template>

<script setup lang="ts">
import { useChatStore } from '~/stores/chat';
import { MAX_STEER_TEXT_LENGTH, pausedNodeLabel } from '~/utils/pauseResume';

const store = useChatStore();
const inputText = ref('');
const textareaRef = ref<HTMLTextAreaElement | null>(null);
const showDsMenu = ref(false);
const showModelMenu = ref(false);

const enabledOptions = computed(
	() =>
		[
			store.requestOptions.nl2sqlOnly,
			store.requestOptions.humanFeedback,
			store.requestOptions.showSqlResults,
		].filter(Boolean).length,
);
function fill(text: string) {
	inputText.value = text;
	nextTick(() => {
		autoResize();
		textareaRef.value?.focus();
	});
}
defineExpose({ fill });
function toggleDsMenu() {
	if (store.isStreaming) return;
	showDsMenu.value = !showDsMenu.value;
	if (showDsMenu.value) showModelMenu.value = false;
}

function toggleModelMenu() {
	if (store.isStreaming) return;
	showModelMenu.value = !showModelMenu.value;
	if (showModelMenu.value) showDsMenu.value = false;
}

async function selectDs(ds: (typeof store.allDatasources)[0]) {
	showDsMenu.value = false;
	await store.switchDatasource(ds);
}

async function selectModel(m: (typeof store.chatModels)[0]) {
	showModelMenu.value = false;
	if (m.id !== undefined) await store.switchModel(m.id);
}

function onNl2sqlChange() {
	if (store.requestOptions.nl2sqlOnly) {
		store.requestOptions.humanFeedback = false;
	}
}

function autoResize() {
	const el = textareaRef.value;
	if (!el) return;
	el.style.height = 'auto';
	el.style.height = Math.min(el.scrollHeight, 200) + 'px';
}

async function handleSend() {
	const query = inputText.value.trim();
	if (!query) return;
	if (!store.currentSession) {
		if (!store.currentAgentId) return;
		await store.createNewSession(store.currentAgentId);
	}
	if (store.isStreaming) return;

	inputText.value = '';
	nextTick(() => {
		if (textareaRef.value) textareaRef.value.style.height = 'auto';
	});

	try {
		await store.sendMessage(query);
	} catch (e) {
		console.error('发送失败', e);
	}
}

async function handleStop() {
	try {
		await store.stopStreaming();
	} catch (e) {
		console.error('停止失败', e);
	}
}

async function handlePause() {
	await store.pauseRun();
}

async function handleResume() {
	try {
		await store.resumeRun(store.steerContent);
	} catch (e) {
		console.error('继续失败', e);
	}
}

async function handleAbandon() {
	await store.abandonPaused();
}

function closeMenus() {
	showDsMenu.value = false;
	showModelMenu.value = false;
}

onMounted(() => document.addEventListener('click', closeMenus));
onUnmounted(() => document.removeEventListener('click', closeMenus));
</script>

<style scoped>
.input-area {
	background: white;
	border-radius: 21px;
	padding: 17px 18px 14px;
	border: 1px solid #dce3f3;
	box-shadow:
		0 10px 34px #3347880d,
		0 2px 5px #2745a107;
	transition: 0.18s;
}
:global(.landing .input-area) {
	border-color: #c2cef9;
	box-shadow:
		0 13px 40px #314eac12,
		0 2px 6px #324ee50b;
}
.input-area:focus-within {
	border-color: #7487fc;
	box-shadow:
		0 0 0 3px #677eff12,
		0 14px 45px #253d9b12;
}
.status-chips {
	display: flex;
	align-items: center;
	gap: 8px;
	min-width: 0;
}
.ds-chip-wrap {
	position: relative;
	min-width: 0;
}
.status-chip,
.settings {
	display: flex;
	align-items: center;
	gap: 6px;
	color: #4f5e78;
	cursor: pointer;
	font-size: 13px;
	background: #f4f6fb;
	border-radius: 9px;
	padding: 7px 10px;
	white-space: nowrap;
	max-width: 195px;
}
.status-chip span {
	overflow: hidden;
	text-overflow: ellipsis;
}
.status-chip:hover,
.settings:hover,
.settings.on {
	background: #ecf0ff;
	color: #4156db;
}
.status-chip.disabled {
	cursor: default;
	opacity: 0.6;
}
.settings {
	background: transparent;
}
.settings b {
	font-size: 11px;
}
.chip-dropdown {
	position: absolute;
	bottom: calc(100% + 8px);
	left: 0;
	z-index: 999;
	background: white;
	border: 1px solid #e2e8f0;
	border-radius: 10px;
	box-shadow: 0 4px 16px rgba(0, 0, 0, 0.1);
	min-width: 200px;
	max-width: 300px;
	max-height: min(35vh, 280px);
	overflow-y: auto;
	padding: 4px 0;
}

.chip-dropdown-item {
	text-decoration: none;
	display: flex;
	align-items: center;
	justify-content: space-between;
	gap: 8px;
	padding: 7px 14px;
	font-size: 13px;
	color: #334155;
	cursor: pointer;
	transition: background 0.1s;
}
.chip-dropdown-item:hover {
	background: #f1f5f9;
}
.chip-dropdown-item.active {
	background: #eff6ff;
	color: #2563eb;
	font-weight: 500;
}
.item-name {
	flex: 1;
	overflow: hidden;
	text-overflow: ellipsis;
	white-space: nowrap;
}
.item-tag {
	flex-shrink: 0;
	font-size: 11px;
	color: #94a3b8;
	background: #f1f5f9;
	border-radius: 4px;
	padding: 1px 5px;
}

/* ── Textarea ────────────────────────────────────────────────────────────────── */
.chat-textarea {
	font: inherit;
	font-size: 15px;
	line-height: 1.7;
	display: block;
	outline: none;
	padding: 2px 4px 10px;
	color: #1b2949;
	resize: none;
	width: 100%;
	min-height: 74px;
	max-height: min(30vh, 200px);
}
.chat-textarea::placeholder {
	color: #8794af;
}
.action-bar,
.action-bar-left {
	display: flex;
	align-items: center;
	gap: 8px;
	min-width: 0;
}
.action-bar {
	justify-content: space-between;
	margin-top: 9px;
}
.extra-options {
	display: grid;
	padding: 6px;
	border: 1px solid #e0e6f1;
	background: white;
	border-radius: 14px;
	box-shadow: 0 12px 38px #1c316326;
}
.option-chip {
	display: flex;
	gap: 10px;
	align-items: center;
	padding: 10px;
	font-size: 14px;
	cursor: pointer;
	border-radius: 9px;
}
.option-chip:hover,
.option-chip.active {
	color: #4056ee;
	background: #edf1ff;
}
.option-chip:has(:disabled) {
	opacity: 0.55;
	cursor: default;
}
.hidden-checkbox {
	order: 1;
	margin-left: auto;
	accent-color: #4056ee;
}
.send-btn {
	background: linear-gradient(145deg, #587bff, #4245ec);
	min-width: 40px;
	width: 40px;
	height: 40px;
	padding: 0;
	border-radius: 13px;
	border: none;
	color: white;
	box-shadow: 0 4px 10px #4245ec22;
}
.send-btn:disabled {
	opacity: 0.74;
}
/* ── Stop button ─────────────────────────────────────────────────────────────── */
.stop-btn {
	display: inline-flex;
	align-items: center;
	gap: 6px;
	padding: 10px 20px;
	background: #ef4444;
	color: white;
	border: none;
	border-radius: 24px;
	font-size: 14px;
	font-weight: 600;
	cursor: pointer;
	transition: background 0.15s;
}
.stop-btn:hover {
	background: #dc2626;
}

/* ── Pause button / panel ────────────────────────────────────────────────────── */
.action-bar-right {
	display: flex;
	align-items: center;
	gap: 8px;
}
.pause-btn {
	display: inline-flex;
	align-items: center;
	gap: 6px;
	padding: 10px 18px;
	background: white;
	color: #2563eb;
	border: 1px solid #93c5fd;
	border-radius: 24px;
	font-size: 14px;
	font-weight: 600;
}
.pause-notice {
	margin-top: 6px;
	font-size: 12px;
	color: #b45309;
}
.paused-panel {
	margin-top: 10px;
	background: #eff6ff;
	border: 1px solid #bfdbfe;
	border-radius: 10px;
	padding: 12px 14px;
}
.paused-header {
	color: #1e40af;
}
.paused-textarea {
	border-color: #bfdbfe;
}
.feedback-btn--resume {
	background: #2563eb;
	color: white;
}

/* ── Human feedback ──────────────────────────────────────────────────────────── */
.human-feedback-panel {
	margin-top: 10px;
	background: #fffbeb;
	border: 1px solid #fde68a;
	border-radius: 10px;
	padding: 12px 14px;
}
.feedback-header {
	display: flex;
	align-items: center;
	font-size: 13px;
	font-weight: 600;
	color: #92400e;
	margin-bottom: 8px;
}
.feedback-textarea {
	width: 100%;
	background: white;
	border: 1px solid #fde68a;
	border-radius: 6px;
	padding: 8px 10px;
	font-size: 13px;
	resize: none;
	outline: none;
	color: #1e293b;
	font-family: inherit;
	margin-bottom: 8px;
}
.feedback-actions {
	display: flex;
	gap: 8px;
}
.feedback-btn {
	display: inline-flex;
	align-items: center;
	padding: 6px 16px;
	border-radius: 6px;
	font-size: 12.5px;
	font-weight: 600;
	border: none;
	cursor: pointer;
	transition: opacity 0.1s;
}
.feedback-btn--accept {
	background: #22c55e;
	color: white;
}
.feedback-btn--reject {
	background: white;
	color: #ef4444;
	border: 1px solid #ef4444;
}
.feedback-btn:hover {
	opacity: 0.85;
}

/* ── Transitions ─────────────────────────────────────────────────────────────── */
.fade-enter-active,
.fade-leave-active {
	transition: opacity 0.15s;
}
.fade-enter-from,
.fade-leave-to {
	opacity: 0;
}
.slide-up-enter-active,
.slide-up-leave-active {
	transition: all 0.2s ease;
}
.slide-up-enter-from,
.slide-up-leave-to {
	transform: translateY(10px);
	opacity: 0;
}

@media (max-width: 700px) {
	.input-area {
		padding: 12px;
		border-radius: 16px;
	}
	.chat-textarea {
		font-size: 14px;
		min-height: 75px;
	}
	.settings span {
		display: none;
	}
	.settings {
		padding: 5px;
	}
	.status-chip {
		font-size: 12px;
		padding: 6px;
		gap: 3px;
		max-width: 31vw;
	}
	.status-chips,
	.action-bar-left {
		gap: 4px;
	}
	.action-bar {
		flex-wrap: wrap;
	}
	.action-bar-right {
		margin-left: auto;
	}
	.send-btn {
		min-width: 34px;
		width: 34px;
		height: 34px;
		border-radius: 10px;
	}
	.ds-chip-wrap:nth-child(2) .chip-dropdown {
		left: -75px;
	}
}
</style>
