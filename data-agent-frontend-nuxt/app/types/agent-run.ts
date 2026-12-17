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

export const statuses: Record<string, string> = {
	RUNNING: '运行中',
	WAITING_FOR_USER: '等待反馈',
	COMPLETED: '已完成',
	FAILED: '失败',
	CANCELLED: '已取消',
	TIMED_OUT: '超时',
	INTERRUPTED: '中断',
};
export interface Run {
	runId: string;
	agent: string | null;
	session: string | null;
	workflow: string;
	mode: string;
	started: string | number | null;
	durationNs: number | null;
	status: string;
	integrity: string;
	collection: string;
	persistence: string;
	models: string[];
	providers: string[];
	interactionCapture: boolean | null;
	tokens: number | null;
	missingUsage: number;
	events: number;
}
export interface Metrics {
	key: string;
	runs: number;
	completed: number;
	failed: number;
	cancelled: number;
	modelCalls: number;
	attempts: number;
	executions: number;
	proposals: number;
	delivered: number;
	toolSuccess: number;
	toolFailures: number;
	rejected: number;
	missingUsage: number;
	input: number | null;
	output: number | null;
	total: number | null;
	cached: number | null;
	averageNs: number | null;
	p50Ns: number | null;
	p95Ns: number | null;
}
export interface Overview {
	totals: Metrics | null;
	statuses: Record<string, number>;
	bucketDays: number;
	trend: Metrics[];
	models: Metrics[];
	nodes: Metrics[];
	tools: Metrics[];
}
export interface RecordsPage {
	total: number;
	items: { run: Run; metrics: Metrics }[];
}
export interface Reference {
	id: string | null;
	status: string;
	bytes: number;
	sha256: string | null;
	reason: string | null;
	policyVersion?: string;
	omissions?: string[];
}
export interface RunEvent {
	eventId: string;
	executionId: string;
	traceId: string | null;
	parentEventId: string | null;
	sequenceNo: number;
	type: string;
	status: string;
	startTime: string | number | null;
	endTime: string | number | null;
	durationNs: number | null;
	error: string | null;
	writeGap: boolean;
	node?: {
		nodeId: string;
		nodeName: string;
		nodeExecutionId: string;
		attempt: number;
		parentNodeId?: string;
		parentNodeExecutionId?: string;
	} | null;
	interaction?: {
		modelCallId: string | null;
		modelAttemptId: string | null;
		attemptNo: number;
		toolCallId: string | null;
		toolExecutionId: string | null;
		receiverCallId: string | null;
		httpStatus: number | null;
		outcome: string | null;
	} | null;
	input?: Reference | null;
	output?: Reference | null;
	mergedState?: Reference | null;
}
export interface RunRow {
	kind: 'node' | 'model' | 'attempt' | 'tool' | 'execution' | 'delivery';
	start: RunEvent;
	end: RunEvent | null;
	model: string | null;
	provider: string | null;
	source: string | null;
	operation: string | null;
	tool: string | null;
	temperature: string | null;
	maxTokens: string | null;
	usage?: {
		input: number | null;
		output: number | null;
		total: number | null;
		cached: number | null;
		status: string;
	} | null;
}
export interface RunTree {
	run: Run;
	events: RunEvent[];
	rows: RunRow[];
	issues: string[];
	children: Record<string, string[]>;
}
export interface Filters {
	run?: string;
	from?: string;
	until?: string;
	status?: string;
	model?: string;
	agent?: string;
	sort?: string;
	offset?: number;
	limit?: number;
}
