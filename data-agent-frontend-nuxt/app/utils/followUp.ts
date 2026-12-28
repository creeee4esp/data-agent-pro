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

import type { ChatMessage } from '../services/chat/index';
import type { GraphNodeResponse } from '../services/graph/index';

/** 复用节点在流程里的名字（后端 TurnReuseNode） */
export const TURN_REUSE_NODE = 'TurnReuseNode';

/**
 * 一次运行是否沿用了之前轮次的选表：走过复用节点，而且之后没有回到表召回（还原失败或表不够时会回到完整流程）。
 */
export function reusedEarlierTurn(blocks: GraphNodeResponse[][]): boolean {
	const nodes = blocks.map((block) => block[0]?.nodeName);
	const reuseAt = nodes.indexOf(TURN_REUSE_NODE);
	return reuseAt >= 0 && !nodes.slice(reuseAt + 1).includes('SchemaRecallNode');
}

/**
 * "完整重新分析"按钮的目标：最后一轮回答沿用了之前的轮次时，返回这一轮的问题；否则返回 null。
 * @param parseBlocks 把 timeline 消息的内容解析成节点块
 */
export function forceNewQuestion(
	messages: ChatMessage[],
	parseBlocks: (content: string) => GraphNodeResponse[][],
): string | null {
	let timelineAt = -1;
	for (let i = messages.length - 1; i >= 0; i--) {
		const message = messages[i];
		if (message?.role === 'user') break;
		if (message?.role === 'assistant' && message.messageType === 'timeline') {
			timelineAt = i;
			break;
		}
	}
	const timeline = messages[timelineAt];
	if (!timeline || !reusedEarlierTurn(parseBlocks(timeline.content))) return null;
	for (let i = timelineAt - 1; i >= 0; i--) {
		if (messages[i]?.role === 'user') return messages[i]!.content;
	}
	return null;
}
