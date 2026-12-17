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

import axios from 'axios';
import type {
	Filters,
	Overview,
	RecordsPage,
	RunTree,
	Metrics,
} from '../../types/agent-run';

export function failureMessage(error: unknown) {
	if (axios.isAxiosError(error)) {
		switch (error.response?.status) {
			case 400:
				return '查询条件或导出范围无效，请检查后重试。';
			case 404:
				return '未找到归档接口或记录，请确认服务已开启。';
			case 503:
				return '归档暂不可用，请检查存储和完整性。';
		}
	}
	return '读取失败，请检查归档服务后重试。';
}

export function archiveClient() {
	const request = async <T>(
		path: string,
		params: Filters = {},
		responseType: 'json' | 'text' | 'blob' = 'json',
	) => {
		const { data } = await axios.get<T>('/api/runs/' + path, {
			params,
			responseType,
			timeout: 60000,
		});
		return data;
	};
	const id = (s: string) => {
		if (!/^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(s))
			throw new Error('Invalid archive ID');
		return s;
	};
	return {
		overview: (f: Filters) => request<Overview>('overview', f),
		list: (f: Filters) => request<RecordsPage>('page', f),
		tree: (run: string) => request<RunTree>(id(run)),
		nodes: (run: string) =>
			request<Metrics[]>('statistics/nodeId', { run: id(run), limit: 200 }),
		payload: (run: string, ref: string) =>
			request<string>(id(run) + '/payload/' + id(ref), {}, 'text'),
		download: (format: 'events' | 'run' | 'summaries', params: Filters) =>
			request<Blob>('export/' + format, params, 'blob'),
	};
}
