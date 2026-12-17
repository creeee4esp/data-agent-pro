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

import { afterEach, describe, it, expect, vi } from 'vitest';
import axios from 'axios';
import { archiveClient, failureMessage } from './index';

describe('运行归档服务', () => {
	const run = '00000000-0000-4000-a000-000000000001';
	const api = archiveClient();
	afterEach(() => {
		vi.restoreAllMocks();
	});
	it('分页、排序和导出使用同一筛选，不附带认证信息', async () => {
		const get = vi
			.spyOn(axios, 'get')
			.mockResolvedValue({ data: { items: [], total: 0 } });
		const filters = {
			model: 'synthetic',
			limit: 10,
			offset: 10,
			sort: 'oldest',
		};
		expect(await api.list(filters)).toEqual({ items: [], total: 0 });
		await api.download('summaries', filters);
		expect(get.mock.calls.map((c) => c[0])).toEqual([
			'/api/runs/page',
			'/api/runs/export/summaries',
		]);
		for (const [, config] of get.mock.calls) {
			expect(config?.params).toEqual(filters);
			expect(config?.headers).toBeUndefined();
		}
		expect(get.mock.calls[1]?.[1]?.responseType).toBe('blob');
	});
	it('树查询不预拉正文，正文保留原始字节对应的文本以便校验', async () => {
		const get = vi.spyOn(axios, 'get').mockResolvedValue({ data: '{"n": 0}' });
		await api.tree(run);
		expect(get).toHaveBeenCalledTimes(1);
		expect(await api.payload(run, run)).toBe('{"n": 0}');
		expect(get).toHaveBeenLastCalledWith(
			'/api/runs/' + run + '/payload/' + run,
			expect.objectContaining({ responseType: 'text' }),
		);
	});
	it('无效历史标识或路径片段在发请求前拒绝', () => {
		const get = vi.spyOn(axios, 'get');
		expect(() => api.tree('../page')).toThrow('Invalid archive ID');
		expect(() => api.payload(run, 'a/b')).toThrow('Invalid archive ID');
		expect(get).not.toHaveBeenCalled();
	});
	it('服务不可用时保留失败，不展示服务器正文', async () => {
		const err = {
			isAxiosError: true,
			response: { status: 503, data: 'private' },
		};
		vi.spyOn(axios, 'get').mockRejectedValue(err);
		await expect(api.download('events', { run })).rejects.toBe(err);
		expect(failureMessage(err)).toContain('归档暂不可用');
		expect(failureMessage(err)).not.toContain('private');
	});
});
