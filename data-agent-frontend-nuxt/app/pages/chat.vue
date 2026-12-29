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
	<div class="chat-page">
		<ChatSidebar />
		<div class="chat-body" :class="{ landing: empty }">
			<ChatMessageList v-show="!empty" />
			<div class="composer">
				<ChatWelcome v-if="empty" />
				<ChatInputArea ref="input" />
				<section v-if="empty" class="ideas" aria-label="示例问题">
					<div class="idea-top">
						<span>试试这样问</span
						><button @click="nextIdeas">
							<v-icon size="15">mdi-refresh</v-icon>换一组
						</button>
					</div>
					<div class="examples">
						<button
							v-for="(item, i) in suggestions[page]"
							:key="item.title"
							class="example"
							@click="input?.fill(item.text)"
						>
							<span class="example-title"
								><v-icon size="18">{{ item.icon }}</v-icon
								>{{ item.title
								}}<v-icon class="out" size="16"
									>mdi-arrow-top-right</v-icon
								></span
							>
							<span>{{ item.text }}</span>
							<svg
								v-if="i === 0"
								class="mini"
								viewBox="0 0 96 36"
								aria-hidden="true"
							>
								<path
									d="M2 30L19 20 32 24 47 12 60 17 75 8 82 11 94 3V36H2Z"
									fill="currentColor"
									opacity=".1"
								/>
								<path
									d="M2 30L19 20 32 24 47 12 60 17 75 8 82 11 94 3"
									stroke="currentColor"
									fill="none"
									stroke-width="2"
								/>
							</svg>
							<svg
								v-else-if="i === 1"
								class="mini"
								viewBox="0 0 96 36"
								aria-hidden="true"
							>
								<rect
									v-for="(h, j) in [10, 16, 23, 14, 26, 21, 32, 27]"
									:key="j"
									:x="j * 12"
									:y="36 - h"
									:height="h"
									width="8"
									rx="2"
									fill="currentColor"
								/>
							</svg>
							<svg v-else class="mini" viewBox="0 0 96 36" aria-hidden="true">
								<path
									d="M0 31Q14 28 26 18T54 17T95 5"
									stroke="currentColor"
									stroke-width="2"
									fill="none"
								/>
								<path
									d="M0 18Q14 25 27 24T54 9T95 19"
									stroke="currentColor"
									stroke-dasharray="4 3"
									stroke-width="2"
									fill="none"
								/>
							</svg>
						</button>
					</div>
				</section>
			</div>
		</div>
	</div>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, watch, computed } from 'vue';
import { useChatStore } from '~/stores/chat';
import agentService from '~/services/agent/index';
import ChatSidebar from '~/components/chat/ChatSidebar.vue';
import ChatMessageList from '~/components/chat/ChatMessageList.vue';
import ChatInputArea from '~/components/chat/ChatInputArea.vue';

const input = ref<InstanceType<typeof ChatInputArea>>();
const page = ref(0);
const suggestions = [
	[
		{
			title: '销售趋势',
			icon: 'mdi-chart-line',
			text: '按月统计去年销售额，绘制趋势图',
		},
		{
			title: '商品排行',
			icon: 'mdi-chart-bar',
			text: '列出上季度销量前十的商品',
		},
		{
			title: '地区对比',
			icon: 'mdi-map-marker-outline',
			text: '对比各地区上个月的订单量和客单价',
		},
	],
	[
		{
			title: '营收变化',
			icon: 'mdi-chart-timeline-variant',
			text: '最近 12 个月的实付金额同比变化如何？',
		},
		{
			title: '品类分析',
			icon: 'mdi-shape-outline',
			text: '按商品品类统计本年度销售额和占比',
		},
		{
			title: '用户分析',
			icon: 'mdi-account-group-outline',
			text: '对比新老用户最近 30 天的消费金额',
		},
	],
	[
		{
			title: '订单趋势',
			icon: 'mdi-chart-line',
			text: '最近 4 周每天的订单量如何变化？',
		},
		{
			title: '客户排行',
			icon: 'mdi-podium',
			text: '列出过去一年累计消费最高的 10 位客户',
		},
		{
			title: '退款对比',
			icon: 'mdi-compare-horizontal',
			text: '按品类对比本季度与上季度的退款率',
		},
	],
];
function nextIdeas() {
	page.value = (page.value + 1) % suggestions.length;
}
const route = useRoute();
const store = useChatStore();
const empty = computed(
	() =>
		!store.currentMessages.length &&
		!store.isStreaming &&
		!store.paused &&
		!store.showHumanFeedback,
);

const currentAgentId = computed(() => {
	const q = route.query.agentId;
	return q ? Number(q) : undefined;
});

async function init(agentId: number) {
	store.currentAgentId = agentId;

	// Load agent info
	try {
		const agent = await agentService.get(agentId);
		if (agent) {
			store.currentAgentName = agent.name || '';
			store.currentAgentAvatar = agent.avatar || '';
			store.currentAgentDescription = agent.description || '';
		}
	} catch {
		/* ignore */
	}

	// Load active model — handled by store.loadSessions

	store.connectSessionStream(agentId);
	await store.loadSessions(agentId);
}

onMounted(async () => {
	if (currentAgentId.value) await init(currentAgentId.value);
});

watch(currentAgentId, async (newId, oldId) => {
	if (newId && newId !== oldId) {
		store.sessions = [];
		store.currentSession = null;
		store.currentMessages = [];
		store.isStreaming = false;
		store.nodeBlocks = [];
		await init(newId);
	}
});

onUnmounted(() => {
	store.disconnectSessionStream();
});
</script>

<style scoped>
.chat-page,
.chat-body {
	height: 100%;
	min-width: 0;
}
.chat-page {
	display: flex;
}
.chat-body {
	flex: 1;
	display: flex;
	flex-direction: column;
	background: #fff;
	overflow: hidden;
}
.composer {
	width: min(960px, calc(100% - 48px));
	margin: 0 auto 22px;
	position: relative;
	flex: none;
}
.landing {
	container-type: inline-size;
	overflow-y: auto;
	overflow-x: hidden;
	background: linear-gradient(180deg, #f2f6ff 0%, #f8faff 43%, white 91%);
}
.landing .composer {
	width: min(820px, calc(100% - 80px));
	margin: auto;
	padding: clamp(22px, 5vh, 62px) 0 clamp(46px, 11vh, 128px);
}
.ideas {
	margin-top: 30px;
}
.idea-top,
.idea-top button,
.example-title {
	display: flex;
	align-items: center;
}
.idea-top {
	justify-content: space-between;
	font-size: 14px;
	font-weight: 550;
	color: #45526c;
	margin: 0 2px 13px;
}
.idea-top button {
	font-size: 13px;
	color: #697896;
	gap: 5px;
	font-weight: 400;
}
.idea-top button:hover {
	color: #4057ec;
}
.examples {
	display: grid;
	grid-template-columns: repeat(3, 1fr);
	gap: 15px;
}
.example {
	--tint: #4867ec;
	position: relative;
	text-align: left;
	padding: 18px 18px 31px;
	background: linear-gradient(145deg, #fff 35%, #f4f7ff);
	border: 1px solid #e3e8f4;
	border-radius: 16px;
	color: #63708b;
	line-height: 1.65;
	display: flex;
	flex-direction: column;
	gap: 9px;
	font-size: 13.5px;
	overflow: hidden;
	transition: 0.18s ease;
}
.example:nth-child(2) {
	--tint: #8a59e9;
	background: linear-gradient(145deg, #fff 35%, #f8f5ff);
}
.example:nth-child(3) {
	--tint: #049e99;
	background: linear-gradient(145deg, #fff 35%, #f0fbfa);
}
.example:hover {
	transform: translateY(-3px);
	border-color: color-mix(in srgb, var(--tint) 42%, white);
	box-shadow: 0 8px 25px #233d8210;
}
.example-title {
	width: 100%;
	color: #202e48;
	font-weight: 600;
	font-size: 15px;
	gap: 8px;
}
.example-title .v-icon {
	color: var(--tint);
}
.example-title .out {
	margin-left: auto;
	color: #9ca8c1;
}
.mini {
	position: absolute;
	bottom: -2px;
	right: 0;
	width: 85px;
	color: var(--tint);
	opacity: 0.38;
}
@media (max-width: 1100px) {
	.landing .composer {
		width: calc(100% - 48px);
	}
}
@media (max-width: 700px) {
	.composer,
	.landing .composer {
		width: calc(100% - 28px);
	}
	.landing .composer {
		padding: 25px 0 36px;
	}
	.examples {
		grid-template-columns: 1fr;
		gap: 9px;
	}
	.example {
		padding: 11px 15px;
		gap: 3px;
		font-size: 13px;
	}
	.example-title {
		font-size: 14px;
	}
	.mini {
		display: none;
	}
	.ideas {
		margin-top: 20px;
	}
}
</style>
