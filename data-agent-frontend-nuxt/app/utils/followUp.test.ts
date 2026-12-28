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

import { describe, expect, it } from 'vitest';
import { TextType, type GraphNodeResponse } from '../services/graph/index';
import type { ChatMessage } from '../services/chat/index';
import { forceNewQuestion, reusedEarlierTurn } from './followUp';

function block(nodeName: string): GraphNodeResponse[] {
	return [
		{
			agentId: '1',
			threadId: 'run-1',
			nodeName,
			textType: TextType.TEXT,
			text: 'x',
			error: false,
			complete: false,
		},
	];
}

function message(role: string, messageType: string, content: string): ChatMessage {
	return { sessionId: 's1', role, messageType, content } as ChatMessage;
}

const parse = (content: string) =>
	content.split(',').map((name) => block(name));

describe('follow-up helpers', () => {
	it('detects a run that reused an earlier turn', () => {
		expect(reusedEarlierTurn(parse('QueryEnhanceNode,TurnReuseNode,PlannerNode'))).toBe(true);
	});

	it('does not count a reuse that fell back to the full flow', () => {
		expect(reusedEarlierTurn(parse('TurnReuseNode,SchemaRecallNode,TableRelationNode'))).toBe(false);
		expect(reusedEarlierTurn(parse('QueryEnhanceNode,SchemaRecallNode'))).toBe(false);
	});

	it('offers the last question when its answer reused an earlier turn', () => {
		const messages = [
			message('user', 'text', '各月销售额'),
			message('assistant', 'timeline', 'QueryEnhanceNode,SchemaRecallNode'),
			message('user', 'text', '只看华东'),
			message('assistant', 'timeline', 'QueryEnhanceNode,TurnReuseNode,PlannerNode'),
		];
		expect(forceNewQuestion(messages, parse)).toBe('只看华东');
	});

	it('offers nothing for a full run or while the latest question has no answer yet', () => {
		const full = [message('user', 'text', 'q'), message('assistant', 'timeline', 'SchemaRecallNode')];
		expect(forceNewQuestion(full, parse)).toBeNull();
		const pending = [
			message('user', 'text', 'q'),
			message('assistant', 'timeline', 'TurnReuseNode'),
			message('user', 'text', 'q2'),
		];
		expect(forceNewQuestion(pending, parse)).toBeNull();
	});
});
