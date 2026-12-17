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

import { archiveClient, failureMessage } from '~/services/agentRuns';
import type { Filters } from '~/types/agent-run';

const client = archiveClient();
export function useRunArchive() {
	const flag = useRuntimeConfig().public.runObservability;
	const agents = inject<Ref<Array<{ id: number; name: string }>>>(
		'run-agents',
		ref([]),
	);
	const enabled = String(flag) === 'true';
	function agentName(id: string | null) {
		return (
			agents.value.find((a) => String(a.id) === id)?.name ??
			(id ? '智能体 #' + id : '未关联')
		);
	}
	return { enabled, client, agents, agentName };
}

export function useRunDownload() {
	const exporting = ref(false),
		downloadError = ref('');
	async function download(
		format: 'run' | 'summaries' | 'events',
		filters: Filters,
	) {
		if (exporting.value) return;
		downloadError.value = '';
		exporting.value = true;
		try {
			const blob = await client.download(format, filters);
			const a = document.createElement('a');
			a.href = URL.createObjectURL(blob);
			a.download =
				'agent-' +
				format +
				'-' +
				Date.now() +
				(format === 'run' ? '.csv' : '.jsonl');
			a.click();
			setTimeout(() => URL.revokeObjectURL(a.href), 1000);
		} catch (e) {
			downloadError.value = failureMessage(e);
		} finally {
			exporting.value = false;
		}
	}
	return { download, exporting, downloadError };
}
