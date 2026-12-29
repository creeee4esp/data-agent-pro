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

import { defineStore } from 'pinia';
import chatService, {
	type ChatSession,
	type ChatMessage,
} from '~/services/chat/index';
import graphService, {
	type GraphRequest,
	type GraphNodeResponse,
	GraphEventType,
	TextType,
} from '~/services/graph/index';
import agentDatasourceService from '~/services/agentDatasource/index';
import { useSessionStateManager } from '~/services/sessionStateManager/index';
import modelConfigService, {
	type ModelConfig,
} from '~/services/modelConfig/index';
import datasourceService, {
	type Datasource as BaseDatasource,
} from '~/services/datasource/index';
import { resolveActiveDatasource } from '~/utils/datasourceSelection';
import { applyReportContent } from '~/utils/reportTimeline';
import {
	type PausedRunInfo,
	pausedNodeLabel,
	removeStepsFrom,
} from '~/utils/pauseResume';
import { applyLatest, rated, type RatingState } from '~/utils/rating';
import axios from 'axios';

export type Datasource = BaseDatasource & { isActive?: boolean };

export interface ExtendedChatSession extends ChatSession {
	editing?: boolean;
	editingTitle?: string;
}

export interface ChatRequestOptions {
	humanFeedback: boolean;
	nl2sqlOnly: boolean;
	showSqlResults: boolean;
	pageSize: number;
}

export const useChatStore = defineStore('chat', () => {
	// ── Session list state ──────────────────────────────────────────────────────
	const sessions = ref<ExtendedChatSession[]>([]);
	const currentSession = ref<ChatSession | null>(null);
	const currentMessages = ref<ChatMessage[]>([]);

	// ── Streaming state ─────────────────────────────────────────────────────────
	const isStreaming = ref(false);
	const nodeBlocks = ref<GraphNodeResponse[][]>([]);

	// ── Human feedback state ────────────────────────────────────────────────────
	const showHumanFeedback = ref(false);
	const lastRequest = ref<GraphRequest | null>(null);
	const feedbackContent = ref('');

	// ── Pause / resume state ────────────────────────────────────────────────────
	/** 当前暂停中的运行；不持久化，刷新页面后暂停作废 */
	const paused = ref<PausedRunInfo | null>(null);
	/** 暂停面板里用户正在写的提示 */
	const steerContent = ref('');
	/** 暂停请求已发出、还没收到结果 */
	const isPausing = ref(false);
	/** 暂停面板上的提示信息（例如"现在还不能暂停"） */
	const pauseNotice = ref('');
	/** 恢复时路由的决定，例如"从「制定计划」重新开始：…"；本轮结束时清空 */
	const resumeNotice = ref('');

	// ── Rating state ────────────────────────────────────────────────────────────
	/** 当前会话最新一轮的打分框状态；不能打分时为 null */
	const rating = ref<RatingState | null>(null);
	/** 提交评分失败时的提示 */
	const ratingError = ref('');

	// ── Request options ─────────────────────────────────────────────────────────
	const requestOptions = ref<ChatRequestOptions>({
		humanFeedback: false,
		nl2sqlOnly: false,
		showSqlResults: false,
		pageSize: 20,
	});

	// ── Report state ────────────────────────────────────────────────────────────
	const reportFormat = ref<'markdown' | 'html'>('markdown');
	const showReportFullscreen = ref(false);
	const fullscreenReportContent = ref('');
	const streamingReportContent = ref('');
	const isReportStreaming = ref(false);

	// ── Chat sidebar collapse state ─────────────────────────────────────────────
	/** 聊天页左侧的历史会话栏默认展开 */
	const chatSidebarCollapsed = ref(false);

	// ── Agent info (set by layout) ──────────────────────────────────────────────
	const currentAgentId = ref<number | undefined>(undefined);
	const activeChatModel = ref('');
	const currentAgentName = ref('');
	const currentAgentAvatar = ref('');
	const currentAgentDescription = ref('');

	// ── Datasource state ──────────────────────────────────────────────────────────
	const allDatasources = ref<Datasource[]>([]);
	const activeDatasource = ref<Datasource | null>(null);

	// ── Model state ──────────────────────────────────────────────────────────────
	const chatModels = ref<ModelConfig[]>([]);
	const activeModelConfig = ref<ModelConfig | null>(null);

	// ── SSE session stream refs (not reactive) ──────────────────────────────────
	let sessionEventSource: EventSource | null = null;
	let sessionReconnectTimer: ReturnType<typeof setTimeout> | null = null;
	let isStoreActive = true;

	const {
		getSessionState,
		syncStateToView,
		saveViewToState,
		deleteSessionState,
	} = useSessionStateManager();

	// ── Session stream ──────────────────────────────────────────────────────────
	function connectSessionStream(agentId: number) {
		if (sessionReconnectTimer) {
			clearTimeout(sessionReconnectTimer);
			sessionReconnectTimer = null;
		}
		if (sessionEventSource) sessionEventSource.close();

		const source = new EventSource(`/api/agent/${agentId}/sessions/stream`);
		source.addEventListener('title-updated', (event) => {
			try {
				const data = JSON.parse((event as MessageEvent<string>).data) as {
					sessionId: string;
					title: string;
				};
				const target = sessions.value.find((s) => s.id === data.sessionId);
				if (target) {
					target.title = data.title;
					target.editingTitle = data.title;
				}
				if (currentSession.value?.id === data.sessionId)
					currentSession.value.title = data.title;
			} catch {
				/* ignore */
			}
		});
		source.onerror = () => {
			source.close();
			sessionEventSource = null;
			if (isStoreActive)
				sessionReconnectTimer = setTimeout(
					() => connectSessionStream(agentId),
					3000,
				);
		};
		sessionEventSource = source;
	}

	function disconnectSessionStream() {
		isStoreActive = false;
		if (sessionReconnectTimer) clearTimeout(sessionReconnectTimer);
		if (sessionEventSource) {
			sessionEventSource.close();
			sessionEventSource = null;
		}
	}

	// ── Session operations ──────────────────────────────────────────────────────
	async function loadSessions(agentId: number) {
		sessions.value = await chatService.getAgentSessions(agentId);
		const firstSession = sessions.value[0];
		if (firstSession) {
			await selectSession(firstSession);
		} else {
			await createNewSession(agentId);
		}
		// Load active global datasources, then resolve the binding for this agent.
		try {
			const list = await datasourceService.getAllDatasource('active');
			let activeDatasourceId: number | undefined;
			try {
				const agentDatasource =
					await agentDatasourceService.getActiveAgentDatasource(agentId);
				activeDatasourceId = agentDatasource.datasourceId;
			} catch {
				// An unbound agent can still select from the global datasource list.
			}
			const resolved = resolveActiveDatasource(list, activeDatasourceId);
			allDatasources.value = resolved.datasources;
			activeDatasource.value = resolved.activeDatasource;
		} catch {
			allDatasources.value = [];
			activeDatasource.value = null;
		}
		// Load chat models
		try {
			const models = await modelConfigService.list();
			chatModels.value = models.filter((m) => m.modelType === 'CHAT');
			const active = chatModels.value.find((m) => m.isActive);
			if (active) {
				activeModelConfig.value = active;
				activeChatModel.value = active.modelName;
			}
		} catch {
			/* ignore */
		}
	}

	async function switchDatasource(ds: Datasource) {
		const agentId = currentAgentId.value;
		const nextDatasourceId = ds?.id;
		if (!agentId || !nextDatasourceId) {
			activeDatasource.value = ds;
			return;
		}
		if (activeDatasource.value?.id === nextDatasourceId) {
			activeDatasource.value = { ...ds, isActive: true };
			return;
		}
		try {
			// 全局数据源列表切换：确保先建立/启用 agent 关联
			// 后端 add 接口会自动禁用该 agent 其他数据源并启用当前数据源
			await agentDatasourceService.addDatasourceToAgent(
				String(agentId),
				nextDatasourceId,
			);
			allDatasources.value = allDatasources.value.map((item) => ({
				...item,
				isActive: item.id === nextDatasourceId,
			}));
			activeDatasource.value = { ...ds, isActive: true };
		} catch (e) {
			console.error('切换数据源失败', e);
		}
	}

	async function switchModel(modelId: number) {
		try {
			await modelConfigService.activate(modelId);
			const models = await modelConfigService.list();
			chatModels.value = models.filter((m) => m.modelType === 'CHAT');
			const active = chatModels.value.find((m) => m.isActive);
			if (active) {
				activeModelConfig.value = active;
				activeChatModel.value = active.modelName;
			}
		} catch (e) {
			console.error('切换模型失败', e);
		}
	}

	async function createNewSession(agentId: number) {
		const newSession = await chatService.createSession(agentId, '新会话');
		sessions.value.unshift(newSession);
		await selectSession(newSession);
		return newSession;
	}

	async function selectSession(session: ChatSession) {
		// 切换会话：暂停中的运行作废
		if (paused.value && currentSession.value?.id !== session.id) {
			await abandonPaused(false);
		}
		// Save current session state
		if (currentSession.value) {
			saveViewToState(currentSession.value.id, { isStreaming, nodeBlocks });
		}
		currentSession.value = session;
		syncStateToView(session.id, { isStreaming, nodeBlocks });
		rating.value = null;
		ratingError.value = '';
		currentMessages.value = await chatService.getSessionMessages(session.id);
		void refreshRating(session.id, false);
	}

	async function renameSession(session: ExtendedChatSession, newTitle: string) {
		await chatService.renameSession(session.id, newTitle);
		session.title = newTitle;
		session.editing = false;
		if (currentSession.value?.id === session.id)
			currentSession.value.title = newTitle;
	}

	async function pinSession(session: ChatSession) {
		await chatService.pinSession(session.id, !session.isPinned);
		session.isPinned = !session.isPinned;
	}

	async function removeSession(session: ChatSession) {
		await chatService.deleteSession(session.id);
		deleteSessionState(session.id);
		sessions.value = sessions.value.filter((s) => s.id !== session.id);
		if (currentSession.value?.id === session.id) {
			currentSession.value = null;
			currentMessages.value = [];
			isStreaming.value = false;
			nodeBlocks.value = [];
			rating.value = null;
		}
	}

	async function clearSessions(agentId: number) {
		await chatService.clearAgentSessions(agentId);
		sessions.value.forEach((s) => deleteSessionState(s.id));
		sessions.value = [];
		currentSession.value = null;
		currentMessages.value = [];
		isStreaming.value = false;
		nodeBlocks.value = [];
		rating.value = null;
	}

	// ── Message send & stream ───────────────────────────────────────────────────
	async function sendMessage(query: string, options: { forceNew?: boolean } = {}) {
		if (!currentSession.value) return;
		// 暂停期间发新问题：后端会作废暂停的运行，前端这里清掉暂停状态
		clearPaused();

		// 用户消息由后端在创建轮次时保存（第一轮时还会生成会话标题），这里只先显示出来；
		// 运行结束后会从后端重新加载消息列表
		currentMessages.value.push({
			sessionId: currentSession.value.id,
			role: 'user',
			content: query,
			messageType: 'text',
		});
		// 新问题：等 TURN_STARTED 给出新的轮次 ID，不能沿用上一轮的
		getSessionState(currentSession.value.id).turnId = null;
		// 新一轮开始后，上一轮不能再打分
		rating.value = null;
		ratingError.value = '';

		const request: GraphRequest = {
			agentId: String(currentAgentId.value || ''),
			conversationId: currentSession.value.id,
			query,
			humanFeedback: requestOptions.value.humanFeedback,
			nl2sqlOnly: requestOptions.value.nl2sqlOnly,
			rejectedPlan: false,
			humanFeedbackContent: undefined,
			// A normal message starts a fresh graph run. The backend returns its run ID
			// and submitFeedback reuses it only when resuming an interrupted graph.
			threadId: undefined,
			// 完整重新分析：后端不判断追问，不沿用之前轮次的选表
			forceNew: options.forceNew || undefined,
		};

		await _sendGraphRequest(request);
	}

	async function _sendGraphRequest(
		request: GraphRequest,
		initialBlocks: GraphNodeResponse[][] = [],
	) {
		const session = currentSession.value;
		if (!session) return;

		const sessionId = session.id;
		const sessionTitle = session.title;
		const sessionState = getSessionState(sessionId);

		// resume / steerText 只对这一次请求有效，不能被之后的人工反馈请求带上
		const reusableRequest: GraphRequest = {
			...request,
			resume: undefined,
			steerText: undefined,
			forceNew: undefined,
		};
		lastRequest.value = reusableRequest;
		isStreaming.value = true;
		pauseNotice.value = '';
		if (!request.resume) resumeNotice.value = '';
		nodeBlocks.value = [...initialBlocks];

		sessionState.isStreaming = true;
		sessionState.nodeBlocks = [...initialBlocks];
		sessionState.lastRequest = reusableRequest;
		sessionState.htmlReportContent = '';
		sessionState.htmlReportSize = 0;
		sessionState.markdownReportContent = '';
		streamingReportContent.value = '';
		isReportStreaming.value = false;

		let currentStepId: string | null = null;
		let currentBlockIndex = -1;
		let finalReply: string | null = null;
		let awaitingHumanFeedback = false;
		let pausedEvent: GraphNodeResponse | null = null;
		let pauseExpired = false;

		let viewSyncRafId: number | null = null;
		function scheduleViewSync() {
			if (viewSyncRafId) return;
			viewSyncRafId = requestAnimationFrame(() => {
				viewSyncRafId = null;
				if (currentSession.value?.id === sessionId) {
					nodeBlocks.value = [...sessionState.nodeBlocks];
				}
			});
		}

		// Throttle report content pushes: batch SSE chunks and push at most
		// once every ~80ms. This prevents excessive re-renders while keeping
		// the typewriter animation looking smooth on the frontend.
		let reportSyncTimer: ReturnType<typeof setTimeout> | null = null;
		const REPORT_SYNC_INTERVAL = 80; // ms
		function scheduleReportSync() {
			if (reportSyncTimer) return;
			reportSyncTimer = setTimeout(() => {
				reportSyncTimer = null;
				if (currentSession.value?.id === sessionId) {
					isReportStreaming.value = true;
					streamingReportContent.value = sessionState.markdownReportContent;
				}
			}, REPORT_SYNC_INTERVAL);
		}

		function flushPendingSync() {
			if (viewSyncRafId) {
				cancelAnimationFrame(viewSyncRafId);
				viewSyncRafId = null;
			}
			if (reportSyncTimer) {
				clearTimeout(reportSyncTimer);
				reportSyncTimer = null;
			}
			if (currentSession.value?.id === sessionId) {
				nodeBlocks.value = [...sessionState.nodeBlocks];
				if (sessionState.markdownReportContent) {
					isReportStreaming.value = true;
					streamingReportContent.value = sessionState.markdownReportContent;
				}
			}
		}

		const closeStream = await graphService.streamSearch(
			request,
			async (response: GraphNodeResponse) => {
				if (response.error) return;
				if (sessionState.lastRequest)
					sessionState.lastRequest.threadId = response.threadId;
				if (response.eventType === GraphEventType.TURN_STARTED) {
					sessionState.turnId = response.turnId || null;
					return;
				}
				if (response.eventType === GraphEventType.FINAL_ANSWER) {
					finalReply = response.text?.trim() || null;
					return;
				}
				if (response.eventType === GraphEventType.HUMAN_FEEDBACK_REQUIRED) {
					awaitingHumanFeedback = true;
					return;
				}
				if (response.eventType === GraphEventType.PAUSED) {
					pausedEvent = response;
					return;
				}
				if (response.eventType === GraphEventType.PAUSE_EXPIRED) {
					pauseExpired = true;
					return;
				}
				if (response.eventType === GraphEventType.RESUMED) {
					// 回退时从目标步骤起的输出都会重跑：先删掉
					sessionState.nodeBlocks = removeStepsFrom(
						sessionState.nodeBlocks,
						response.stepId || undefined,
					);
					currentStepId = null;
					currentBlockIndex = -1;
					const reason = response.text?.trim();
					if (reason) {
						const notice = `从「${pausedNodeLabel(response.nodeName)}」重新开始：${reason}`;
						if (currentSession.value?.id === sessionId) resumeNotice.value = notice;
						const noticeMsg: ChatMessage = {
							sessionId,
							role: 'assistant',
							content: notice,
							messageType: 'text',
							turnId: sessionState.turnId ?? undefined,
						};
						const saved = await chatService
							.saveMessage(sessionId, noticeMsg)
							.catch((e) => {
								console.error(e);
								return null;
							});
						if (saved && currentSession.value?.id === sessionId)
							currentMessages.value.push(saved);
					}
					scheduleViewSync();
					return;
				}

				const responseStepId =
					response.stepId || `${response.nodeName}:${response.attempt || 1}`;
				const isNewStep = currentStepId !== responseStepId;
				if (isNewStep) {
					sessionState.nodeBlocks.push([{ ...response }]);
					currentBlockIndex = sessionState.nodeBlocks.length - 1;
					currentStepId = responseStepId;
				}
				const currentBlock = sessionState.nodeBlocks[currentBlockIndex];

				if (response.nodeName === 'ReportGeneratorNode') {
					if (response.textType === 'HTML') {
						sessionState.htmlReportContent += response.text;
						sessionState.htmlReportSize = sessionState.htmlReportContent.length;
						const rn = currentBlock;
						if (rn)
							rn[0].text = `正在收集HTML报告... 已收集 ${sessionState.htmlReportSize} 字节`;
					} else if (response.textType === 'MARK_DOWN') {
						sessionState.markdownReportContent += response.text;
						scheduleReportSync();
						applyReportContent(
							currentBlock,
							sessionState.markdownReportContent,
							TextType.MARK_DOWN,
						);
					}
				} else if (response.textType === TextType.RESULT_SET) {
					if (!isNewStep && currentBlock) currentBlock.push({ ...response });
				} else if (!isNewStep && currentBlock) {
					currentBlock.push({ ...response });
				}

				scheduleViewSync();
			},
			async (error: Error) => {
				console.error('Stream error:', error);
				flushPendingSync();
				if (currentSession.value?.id === sessionId) resumeNotice.value = '';

				if (sessionState.nodeBlocks.length > 0) {
					const msg: ChatMessage = {
						sessionId,
						role: 'assistant',
						content: JSON.stringify(sessionState.nodeBlocks),
						messageType: 'timeline',
						turnId: sessionState.turnId ?? undefined,
					};
					await chatService
						.saveMessage(sessionId, msg)
						.catch((e) => console.error(e));
				}

				// Save error message
				const errorMsg: ChatMessage = {
					sessionId,
					role: 'assistant',
					content: error.message || '请求失败，请检查网络连接并重试。',
					messageType: 'error',
					turnId: sessionState.turnId ?? undefined,
				};
				await chatService
					.saveMessage(sessionId, errorMsg)
					.catch((e) => console.error(e));

				sessionState.isStreaming = false;
				sessionState.closeStream = null;
				currentStepId = null;
				if (currentSession.value?.id === sessionId) {
					isStreaming.value = false;
					isReportStreaming.value = false;
					streamingReportContent.value = '';
					currentMessages.value =
						await chatService.getSessionMessages(sessionId);
				}
			},
			async () => {
				flushPendingSync();
				if (currentSession.value?.id === sessionId) resumeNotice.value = '';
				const pausedResponse = pausedEvent as GraphNodeResponse | null;
				if (pausedResponse) {
					// 暂停：保留已有的输出，不保存时间线（恢复跑完后一起保存）
					sessionState.isStreaming = false;
					currentStepId = null;
					await closeStream();
					sessionState.closeStream = null;
					if (currentSession.value?.id === sessionId) {
						isStreaming.value = false;
						isReportStreaming.value = false;
						streamingReportContent.value = '';
						paused.value = {
							threadId: pausedResponse.threadId,
							node: pausedResponse.nodeName,
							stepId: pausedResponse.stepId || undefined,
						};
						pauseNotice.value = '';
						watchPageHide(sessionId, pausedResponse.threadId);
					}
					return;
				}
				if (sessionState.nodeBlocks.length > 0) {
					const timelineMsg: ChatMessage = {
						sessionId,
						role: 'assistant',
						content: JSON.stringify(sessionState.nodeBlocks),
						messageType: 'timeline',
						turnId: sessionState.turnId ?? undefined,
					};
					const savedTimeline = await chatService
						.saveMessage(sessionId, timelineMsg)
						.catch((e) => {
							console.error(e);
							return null;
						});
					if (savedTimeline && currentSession.value?.id === sessionId)
						currentMessages.value.push(savedTimeline);
				}

				if (finalReply) {
					const replyMessage: ChatMessage = {
						sessionId,
						role: 'assistant',
						content: finalReply,
						messageType: 'text',
						turnId: sessionState.turnId ?? undefined,
					};
					await chatService
						.saveMessage(sessionId, replyMessage)
						.catch((e) => console.error(e));
				}

				if (pauseExpired) {
					const expiredMsg: ChatMessage = {
						sessionId,
						role: 'assistant',
						content: '暂停已过期，请重新提问。',
						messageType: 'warning',
						turnId: sessionState.turnId ?? undefined,
					};
					await chatService
						.saveMessage(sessionId, expiredMsg)
						.catch((e) => console.error(e));
				}

				if (awaitingHumanFeedback && !finalReply) {
					showHumanFeedback.value = true;
				} else {
					sessionState.isStreaming = false;
					if (currentSession.value?.id === sessionId) isStreaming.value = false;
				}

				if (currentSession.value?.id === sessionId) {
					isReportStreaming.value = false;
					streamingReportContent.value = '';
				}

				currentStepId = null;
				await closeStream();
				sessionState.closeStream = null;
				if (currentSession.value?.id === sessionId) {
					currentMessages.value =
						await chatService.getSessionMessages(sessionId);
					nodeBlocks.value = [];
					// 正常结束才可能能打分；等待审批时轮次还没完成，后端会返回不能打分
					if (!(awaitingHumanFeedback && !finalReply)) {
						void refreshRating(sessionId, true);
					}
				}
				console.log(`会话[${sessionTitle}]处理完成`);
			},
		);
		sessionState.closeStream = closeStream;
	}

	async function stopStreaming() {
		if (!currentSession.value) return;
		const sessionId = currentSession.value.id;
		const sessionState = getSessionState(sessionId);
		if (!sessionState.closeStream) return;

		try {
			await sessionState.closeStream(true);
		} catch (error) {
			console.error('停止后端图任务失败:', error);
		}
		sessionState.closeStream = null;
		sessionState.isStreaming = false;
		sessionState.nodeBlocks = [];

		// Save user-terminated warning message
		const warningMsg: ChatMessage = {
			sessionId,
			role: 'assistant',
			content: '用户已终止本次对话。',
			messageType: 'warning',
			turnId: sessionState.turnId ?? undefined,
		};
		await chatService
			.saveMessage(sessionId, warningMsg)
			.catch((e) => console.error(e));

		if (currentSession.value?.id === sessionId) {
			isStreaming.value = false;
			nodeBlocks.value = [];
			isReportStreaming.value = false;
			streamingReportContent.value = '';
			currentMessages.value = await chatService.getSessionMessages(sessionId);
		}
	}

	// ── Pause / resume ──────────────────────────────────────────────────────────
	/** 暂停中的运行属于哪个会话 */
	let pausedSessionId: string | null = null;
	let pageHideHandler: (() => void) | null = null;

	/** 暂停期间关闭或刷新页面：按停止处理，让后端立即删除 checkpoint（R5） */
	function watchPageHide(sessionId: string, threadId: string) {
		unwatchPageHide();
		pausedSessionId = sessionId;
		if (typeof window === 'undefined') return;
		pageHideHandler = () => {
			void graphService.stopRun(sessionId, threadId).catch(() => undefined);
		};
		window.addEventListener('pagehide', pageHideHandler);
	}

	function unwatchPageHide() {
		if (pageHideHandler && typeof window !== 'undefined') {
			window.removeEventListener('pagehide', pageHideHandler);
		}
		pageHideHandler = null;
	}

	function clearPaused() {
		unwatchPageHide();
		paused.value = null;
		pausedSessionId = null;
		steerContent.value = '';
		pauseNotice.value = '';
	}

	/** 运行中点暂停：后端取消执行并保留 checkpoint，随后这次运行的 SSE 收到 PAUSED 并结束 */
	async function pauseRun() {
		if (!currentSession.value || !isStreaming.value || isPausing.value) return;
		const threadId = getSessionState(currentSession.value.id).lastRequest?.threadId;
		if (!threadId) {
			pauseNotice.value = '刚开始运行，请稍后再暂停。';
			return;
		}
		isPausing.value = true;
		pauseNotice.value = '';
		try {
			const result = await graphService.pauseRun(threadId);
			if (result.httpStatus === 409) {
				pauseNotice.value =
					result.status === 'AWAITING_HUMAN_FEEDBACK'
						? '正在等待计划确认，无需暂停。'
						: '现在还不能暂停（刚开始或即将完成），请稍后再试。';
			}
		} catch (e) {
			console.error('暂停失败', e);
			pauseNotice.value = '暂停失败，请重试。';
		} finally {
			isPausing.value = false;
		}
	}

	/** 写完提示（可为空）后继续：被打断的节点带着提示重跑，前端先清掉它那半截输出 */
	async function resumeRun(steerText: string) {
		const info = paused.value;
		const session = currentSession.value;
		if (!info || !session || !lastRequest.value) return;
		const sessionState = getSessionState(session.id);
		const text = steerText.trim().slice(0, 2000);
		// 不在这里删输出：要删哪些由后端的 RESUMED 事件决定（可能回退到更早的步骤）
		const blocks = [...sessionState.nodeBlocks];
		clearPaused();

		if (text) {
			const hint: ChatMessage = {
				sessionId: session.id,
				role: 'user',
				content: `补充提示：${text}`,
				messageType: 'text',
				turnId: sessionState.turnId ?? undefined,
			};
			const saved = await chatService
				.saveMessage(session.id, hint)
				.catch((e) => {
					console.error(e);
					return null;
				});
			if (saved) currentMessages.value.push(saved);
		}

		await _sendGraphRequest(
			{
				...lastRequest.value,
				threadId: info.threadId,
				humanFeedbackContent: undefined,
				rejectedPlan: false,
				resume: true,
				steerText: text || undefined,
			},
			blocks,
		);
	}

	/** 放弃暂停中的运行：后端删除 checkpoint；saveWarning 为 true 时在会话里记一条终止提示 */
	async function abandonPaused(saveWarning = true) {
		const info = paused.value;
		const sessionId = pausedSessionId;
		clearPaused();
		if (!info || !sessionId) return;
		await graphService
			.stopRun(sessionId, info.threadId)
			.catch((e) => console.error('放弃暂停的运行失败', e));
		const sessionState = getSessionState(sessionId);
		sessionState.nodeBlocks = [];
		if (currentSession.value?.id === sessionId) nodeBlocks.value = [];
		if (!saveWarning) return;
		const warningMsg: ChatMessage = {
			sessionId,
			role: 'assistant',
			content: '用户已终止本次对话。',
			messageType: 'warning',
			turnId: sessionState.turnId ?? undefined,
		};
		await chatService
			.saveMessage(sessionId, warningMsg)
			.catch((e) => console.error(e));
		if (currentSession.value?.id === sessionId)
			currentMessages.value = await chatService.getSessionMessages(sessionId);
	}

	async function submitFeedback(rejected: boolean, content: string) {
		if (!lastRequest.value) return;
		showHumanFeedback.value = false;
		feedbackContent.value = '';
		const newRequest: GraphRequest = {
			...lastRequest.value,
			rejectedPlan: rejected,
			humanFeedbackContent: content || 'Accept',
		};
		await _sendGraphRequest(newRequest);
	}

	// ── Report utils ────────────────────────────────────────────────────────────
	function openReportFullscreen(content: string) {
		fullscreenReportContent.value = content;
		showReportFullscreen.value = true;
	}

	async function downloadHtmlReport(content: string) {
		if (!currentSession.value) return;
		await chatService.downloadHtmlReport(currentSession.value.id, content);
	}

	// ── Rating ──────────────────────────────────────────────────────────────────
	/**
	 * 重新查当前会话最新一轮的评分状态（rating spec 第 5 节）。
	 * @param keepDismissed 同一个页面里一次运行结束后为 true；进入会话时为 false，关闭过的打分框会重新出现
	 */
	async function refreshRating(sessionId: string, keepDismissed: boolean) {
		try {
			const latest = await chatService.getLatestFeedback(sessionId);
			if (currentSession.value?.id === sessionId) {
				rating.value = applyLatest(rating.value, latest, keepDismissed);
			}
		} catch (e) {
			console.error('加载评分状态失败:', e);
			if (currentSession.value?.id === sessionId) rating.value = null;
		}
	}

	async function submitRating(score: number) {
		const session = currentSession.value;
		const state = rating.value;
		if (!session || !state) return;
		ratingError.value = '';
		try {
			await chatService.rateTurn(session.id, state.turnId, score);
			if (currentSession.value?.id === session.id && rating.value?.turnId === state.turnId) {
				rating.value = rated(rating.value, score);
			}
		} catch (e) {
			// 已经不是最新的已完成轮次（例如别的页面又问了新问题）：直接隐藏，不报错
			if (axios.isAxiosError(e) && e.response?.status === 409) {
				rating.value = null;
				return;
			}
			console.error('提交评分失败:', e);
			ratingError.value = '评分提交失败，请稍后重试';
		}
	}

	function dismissRating() {
		if (rating.value) rating.value = { ...rating.value, dismissed: true };
	}

	/** 已打分时展开（改分）或收起 */
	function setRatingCollapsed(collapsed: boolean) {
		if (rating.value) rating.value = { ...rating.value, collapsed };
		ratingError.value = '';
	}

	return {
		// state
		sessions,
		currentSession,
		currentMessages,
		isStreaming,
		nodeBlocks,
		showHumanFeedback,
		lastRequest,
		feedbackContent,
		paused,
		steerContent,
		isPausing,
		pauseNotice,
		resumeNotice,
		requestOptions,
		rating,
		ratingError,
		showReportFullscreen,
		fullscreenReportContent,
		streamingReportContent,
		isReportStreaming,
		currentAgentId,
		chatSidebarCollapsed,
		activeChatModel,
		currentAgentName,
		currentAgentAvatar,
		currentAgentDescription,
		allDatasources,
		activeDatasource,
		chatModels,
		activeModelConfig,
		// actions
		connectSessionStream,
		disconnectSessionStream,
		loadSessions,
		createNewSession,
		selectSession,
		renameSession,
		pinSession,
		removeSession,
		clearSessions,
		sendMessage,
		stopStreaming,
		submitFeedback,
		pauseRun,
		resumeRun,
		abandonPaused,
		openReportFullscreen,
		downloadHtmlReport,
		submitRating,
		dismissRating,
		setRatingCollapsed,
		switchDatasource,
		switchModel,
	};
});
