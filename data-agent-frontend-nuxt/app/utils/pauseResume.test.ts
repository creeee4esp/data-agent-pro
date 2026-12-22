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
import { pausedNodeLabel, removeInterruptedStep } from './pauseResume';

function event(stepId: string, text: string): GraphNodeResponse {
	return {
		agentId: '1',
		threadId: 'run-1',
		stepId,
		attempt: 1,
		nodeName: stepId.split('-')[0] ?? '',
		textType: TextType.TEXT,
		text,
		error: false,
		complete: false,
	};
}

describe('pause / resume helpers', () => {
	it('removes only the interrupted step', () => {
		const blocks = [
			[event('PlannerNode-7', 'plan')],
			[event('SqlGenerateNode-8', 'SEL'), event('SqlGenerateNode-8', 'ECT')],
		];

		const result = removeInterruptedStep(blocks, 'SqlGenerateNode-8');

		expect(result).toHaveLength(1);
		expect(result[0]?.[0]?.stepId).toBe('PlannerNode-7');
		expect(blocks).toHaveLength(2);
	});

	it('keeps everything when the interrupted node had no output yet', () => {
		const blocks = [[event('PlannerNode-7', 'plan')]];

		expect(removeInterruptedStep(blocks, undefined)).toEqual(blocks);
		expect(removeInterruptedStep(blocks, 'SqlGuardNode-9')).toEqual(blocks);
	});

	it('labels known nodes in Chinese and passes unknown ones through', () => {
		expect(pausedNodeLabel('SQL_GENERATE_NODE')).toBe('生成 SQL');
		expect(pausedNodeLabel('SOMETHING_NEW')).toBe('SOMETHING_NEW');
		expect(pausedNodeLabel(undefined)).toBe('');
	});
});
