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
	<v-app id="app">
		<v-main>
			<BaseDrawer v-model="drawer" :drawer-width="242">
				<template #drawer>
					<div class="sage-nav">
						<div class="brand-row">
							<NuxtLink
								class="brand"
								:to="{ path: '/chat', query: { agentId: selectedAgentId } }"
								@click="mobile && (drawer = false)"
								><img src="/datasage.svg" width="36" alt="" />DataSage</NuxtLink
							>
							<button
								v-if="mobile"
								aria-label="关闭菜单"
								@click="drawer = false"
							>
								<v-icon>mdi-close</v-icon>
							</button>
						</div>
						<v-select
							class="agent-select"
							aria-label="当前智能体"
							v-model="selectedAgentId"
							:items="agentOptions"
							item-title="title"
							item-value="value"
							variant="outlined"
							density="compact"
							hide-details
							placeholder="选择智能体"
							menu-icon="mdi-chevron-down"
							@update:model-value="handleAgentSwitch"
						>
							<template #prepend-inner
								><span class="mini-agent"
									><v-icon size="18">mdi-robot-outline</v-icon></span
								></template
							>
							<template #item="{ props, item }"
								><v-list-item
									v-bind="props"
									:subtitle="item.raw.subtitle || undefined"
							/></template>
						</v-select>
						<nav aria-label="主导航">
							<section v-for="group in navGroups" :key="group.title">
								<h2>{{ group.title }}</h2>
								<button
									v-for="[path, label, icon] in group.links"
									:key="path"
									class="nav-row"
									:aria-current="route.path === path ? 'page' : undefined"
									@click="navigateToPath(path)"
								>
									<v-icon size="20">{{ icon }}</v-icon
									>{{ label }}
								</button>
							</section>
						</nav>
						<div class="nav-bottom">
							<button class="new-agent" @click="navigateToPath('/agent/new')">
								<v-icon size="18">mdi-plus</v-icon>新建智能体
							</button>
						</div>
					</div>
				</template>
				<template #header="{ toggle }">
					<button aria-label="切换导航" class="bar-icon" @click="toggle">
						<v-icon size="21">mdi-page-layout-sidebar-left</v-icon>
					</button>
					<span class="split"></span
					><strong class="page-name">{{ currentRouteTitle }}</strong>
					<v-spacer />
					<template v-if="route.path === '/chat'">
						<button
							class="bar-action"
							aria-label="历史会话"
							:aria-pressed="!chat.chatSidebarCollapsed"
							:title="chat.chatSidebarCollapsed ? '展开历史会话' : '收起历史会话'"
							@click="chat.chatSidebarCollapsed = !chat.chatSidebarCollapsed"
						>
							<v-icon size="18">mdi-history</v-icon><span>历史会话</span>
						</button>
						<button
							class="bar-action new-chat"
							:disabled="!chat.currentAgentId || creating"
							@click="newSession"
						>
							<v-icon size="18">mdi-plus</v-icon>新会话
						</button>
					</template>
				</template>
				<slot />
			</BaseDrawer>
		</v-main>

		<ConfirmDialog
			v-model="dialogState.isVisible"
			:title="dialogState.title"
			:message="dialogState.message"
			:prepend-icon="dialogState.icon"
			:confirm-text="dialogState.confirmText"
			@confirm="handleGlobalConfirm"
		/>
		<Tip />
	</v-app>
</template>

<script setup lang="ts">
import BaseDrawer from '../components/BaseDrawer/index.vue';
import agentService from '~/services/agent/index';
import { useChatStore } from '~/stores/chat';

const { dialogState, handleGlobalConfirm } = useConfirm();
const drawer = ref(true);
const chat = useChatStore();
const mobile = ref(false);
const router = useRouter();
const route = useRoute();
const navGroups = [
	{
		title: '工作空间',
		links: [
			['/chat', '数据问答', 'mdi-message-processing-outline'],
			['/prompt-config', '提示词配置', 'mdi-text-box-edit-outline'],
		],
	},
	{
		title: '知识库',
		links: [
			['/knowledge/business', '业务知识', 'mdi-book-open-outline'],
			['/knowledge/agents', '智能体知识库', 'mdi-folder-multiple-outline'],
			['/knowledge/semantic-models', '语义模型', 'mdi-graph-outline'],
		],
	},
	{
		title: '管理',
		links: [
			['/system/agents', '智能体管理', 'mdi-robot-outline'],
			['/system/data-sources', '数据连接', 'mdi-database-outline'],
			['/system/model-config', '模型配置', 'mdi-cube-outline'],
		],
	},
];
const compact = window.matchMedia('(max-width: 900px)');
function resize() {
	mobile.value = compact.matches;
	drawer.value = !mobile.value;
}
resize();
onMounted(() => compact.addEventListener('change', resize));
onUnmounted(() => compact.removeEventListener('change', resize));
const creating = ref(false);
async function newSession() {
	if (!chat.currentAgentId || creating.value) return;
	creating.value = true;
	try {
		await chat.createNewSession(chat.currentAgentId);
	} finally {
		creating.value = false;
	}
}

type DrawerAgentOption = {
	id: number;
	name: string;
	title: string;
	value: number;
	subtitle: string;
	avatar?: string;
	tags?: string;
};

const agents = ref<DrawerAgentOption[]>([]);
const selectedAgentId = ref<number | undefined>(undefined);

const routeTitleMap: Record<string, string> = {
	'/chat': '数据问答',
	'/dashboard': '数据看板',
	'/prompt-config': '提示词配置',
	'/knowledge/business': '业务知识配置',
	'/knowledge/agents': '智能体知识库',
	'/knowledge/semantic-models': '语义模型配置',
	'/system/data-sources': '数据连接',
	'/system/model-config': '模型配置',
	'/system/settings': '通用设置',
	'/system/agents': '智能体管理',
	'/agent': '智能体列表',
	'/agent/new': '新建智能体',
};

const agentOptions = computed(() => agents.value);

const currentRouteTitle = computed(() => {
	if (route.path.startsWith('/agent/') && route.path !== '/agent/new') {
		return '智能体详情';
	}
	return routeTitleMap[route.path] || 'DataSage';
});

function parseRouteAgentId() {
	const pathId = Number(route.params.id);
	if (
		route.path.startsWith('/agent/') &&
		route.path !== '/agent/new' &&
		Number.isFinite(pathId) &&
		pathId > 0
	) {
		return pathId;
	}
	const queryId = Number(route.query.agentId);
	if (Number.isFinite(queryId) && queryId > 0) {
		return queryId;
	}
	return undefined;
}

function getQueryWithAgentId(agentId?: number) {
	const query: Record<string, string> = {};
	Object.keys(route.query).forEach((key) => {
		const value = route.query[key];
		if (key === 'agentId') return;
		if (Array.isArray(value)) {
			if (value[0]) query[key] = String(value[0]);
		} else if (value !== undefined) {
			query[key] = String(value);
		}
	});
	if (agentId) query.agentId = String(agentId);
	return query;
}

function applyAgentToCurrentRoute(agentId: number, replace = false) {
	if (route.path === '/agent/new') return;
	const target =
		route.path.startsWith('/agent/') && route.path !== '/agent/new'
			? { path: `/agent/${agentId}` }
			: { path: route.path, query: getQueryWithAgentId(agentId) };
	if (replace) {
		router.replace(target);
	} else {
		router.push(target);
	}
}

function navigateToPath(path: string) {
	if (mobile.value) drawer.value = false;
	if (path === '/agent/new') {
		if (route.path !== path) router.push({ path });
		return;
	}
	if (
		route.path === path &&
		path.startsWith('/agent/') &&
		selectedAgentId.value
	) {
		return;
	}
	if (selectedAgentId.value) {
		if (path.startsWith('/agent/') && path !== '/agent/new') {
			router.push({ path: `/agent/${selectedAgentId.value}` });
			return;
		}
		router.push({ path, query: { agentId: String(selectedAgentId.value) } });
		return;
	}
	router.push({ path });
}

function handleAgentSwitch(value: number | string | undefined) {
	const id = Number(value);
	if (!Number.isFinite(id) || id <= 0) return;
	if (mobile.value) drawer.value = false;
	selectedAgentId.value = id;
	applyAgentToCurrentRoute(id);
}

useHead({ title: () => currentRouteTitle.value + ' · DataSage' });
async function loadAgents() {
	const list = await agentService.list();
	agents.value = list
		.filter((item) => item.id !== undefined && item.id > 0)
		.map((item) => {
			const raw = item as unknown as Record<string, unknown>;
			return {
				id: item.id as number,
				name: item.name || `Agent ${item.id}`,
				title: item.name || `Agent ${item.id}`,
				value: item.id as number,
				subtitle: typeof raw.tags === 'string' ? raw.tags : '',
				avatar: typeof raw.avatar === 'string' ? raw.avatar : undefined,
				tags: typeof raw.tags === 'string' ? raw.tags : '',
			};
		});
}

function syncSelectedFromRoute() {
	const routeAgentId = parseRouteAgentId();
	if (routeAgentId && agents.value.some((item) => item.id === routeAgentId)) {
		selectedAgentId.value = routeAgentId;
	}
}

onMounted(async () => {
	await loadAgents();
	syncSelectedFromRoute();
	const firstAgent = agents.value[0];
	if (!selectedAgentId.value && firstAgent?.id) {
		selectedAgentId.value = firstAgent.id;
		applyAgentToCurrentRoute(selectedAgentId.value, true);
	}
});

watch(
	() => route.fullPath,
	() => {
		syncSelectedFromRoute();
	},
);
</script>

<style scoped>
.sage-nav {
	height: 100%;
	width: 242px;
	display: flex;
	flex-direction: column;
	padding: 0 16px;
	overflow: auto;
}
.brand-row,
.brand,
.nav-row,
.new-agent,
.bar-action,
.bar-icon,
.mini-agent {
	display: flex;
	align-items: center;
}
.brand-row {
	min-height: 82px;
	justify-content: space-between;
	padding: 0 6px;
}
.brand {
	gap: 10px;
	text-decoration: none;
	color: #121d3c;
	font:
		700 24px/1 Arial,
		sans-serif;
	letter-spacing: -1.1px;
}
.agent-select {
	flex: none;
	background: white;
	border-radius: 12px;
	margin: 0 2px 7px;
	box-shadow: 0 2px 4px #24336f05;
}
.agent-select :deep(.v-field) {
	border-radius: 11px;
	min-height: 48px;
	font-size: 13px;
	font-weight: 550;
	--v-field-padding-start: 10px;
}
.agent-select :deep(.v-field__input) {
	padding-inline: 4px 0;
}
.agent-select :deep(.v-field__append-inner) {
	padding-inline-start: 0;
}
.agent-select :deep(.v-field__outline) {
	color: #b0bbd3;
	--v-field-border-opacity: 0.44;
}
.agent-select :deep(.v-select__selection-text) {
	white-space: nowrap;
	text-overflow: ellipsis;
	overflow: hidden;
}
.mini-agent {
	border-radius: 8px;
	color: #5263e9;
	background: #edf0ff;
	justify-content: center;
	width: 28px;
	height: 28px;
	margin-right: 0;
}
nav {
	flex: 1;
}
nav section {
	margin: 24px 0;
}
nav h2 {
	font-size: 12px;
	font-weight: 500;
	color: #8490a6;
	margin: 0 13px 8px;
	letter-spacing: 0.6px;
}
.nav-row,
.new-agent {
	font-size: 14px;
	color: #465371;
	width: 100%;
	height: 42px;
	padding: 0 13px;
	border-radius: 10px;
	gap: 13px;
	margin: 3px 0;
	transition: background 0.15s;
}
.nav-row .v-icon {
	color: #697995;
}
.nav-row:hover,
.bar-icon:hover,
.bar-action:hover {
	background: #edf1fa;
}
.nav-row[aria-current],
.nav-row[aria-current] .v-icon {
	color: #3e54e8;
	background: #e7ecff;
	font-weight: 600;
}
.nav-bottom {
	padding: 14px 0 17px;
	border-top: 1px solid #e5e9f2;
}
.new-agent {
	justify-content: center;
	border: 1px solid #dae1ef;
	background: white;
	gap: 6px;
}
.new-agent:hover {
	color: #425bf5;
	border-color: #a7b7fa;
}
.bar-icon,
.bar-action {
	height: 35px;
	padding: 0 10px;
	gap: 6px;
	border-radius: 9px;
	font-size: 13px;
	color: #51607b;
}
.bar-icon {
	padding: 0 7px;
}
.split {
	height: 17px;
	border-left: 1px solid #e0e5ee;
	margin: 0 16px 0 10px;
}
.page-name {
	font-size: 15px;
	color: #23314b;
	font-weight: 600;
}
.new-chat {
	background: #445cf5;
	color: white;
	margin-left: 10px;
	padding: 0 14px;
}
.new-chat:hover {
	background: #3549d9;
}
button:disabled {
	opacity: 0.5;
}
@media (max-width: 600px) {
	.bar-action span {
		display: none;
	}
	.new-chat {
		margin-left: 2px;
	}
	.split {
		margin: 0 9px;
	}
}
</style>
