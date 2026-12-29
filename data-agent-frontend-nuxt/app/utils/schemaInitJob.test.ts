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
import { formatJobTime, isJobActive, jobProgress, jobStatusText, type SchemaInitJob } from './schemaInitJob';

const base: SchemaInitJob = {
  id: 1,
  datasourceId: 3,
  triggerType: 'MANUAL',
  status: 'PENDING',
  phase: null,
  tableTotal: 0,
  tableDone: 0,
  docTotal: 0,
  docDone: 0,
};

describe('schema init job helpers', () => {
  it('treats pending and running jobs as active', () => {
    expect(isJobActive(base)).toBe(true);
    expect(isJobActive({ ...base, status: 'RUNNING' })).toBe(true);
    expect(isJobActive({ ...base, status: 'SUCCEEDED' })).toBe(false);
    expect(isJobActive({ ...base, status: 'FAILED' })).toBe(false);
    expect(isJobActive(null)).toBe(false);
  });

  it('shows queued and the reading phase', () => {
    expect(jobStatusText(base)).toBe('排队中');
    expect(jobProgress(base)).toBeNull();

    const reading = { ...base, status: 'RUNNING' as const, phase: 'READING' as const };
    expect(jobStatusText(reading)).toBe('读取表结构');
    expect(jobProgress(reading)).toBeNull();
    expect(jobStatusText({ ...reading, tableTotal: 3298, tableDone: 120 })).toBe('读取表结构 120/3298');
    expect(jobProgress({ ...reading, tableTotal: 3298, tableDone: 120 })).toBe(4);
  });

  it('shows the writing phase and then replacing old vectors', () => {
    const writing = {
      ...base,
      status: 'RUNNING' as const,
      phase: 'WRITING' as const,
      tableTotal: 10,
      tableDone: 10,
      docTotal: 24000,
      docDone: 6000,
    };
    expect(jobStatusText(writing)).toBe('同步变化 6000/24000');
    expect(jobProgress(writing)).toBe(25);

    // 只有全量重建有"替换旧向量"这一步
    expect(jobStatusText({ ...writing, docDone: 24000 })).toBe('同步变化 24000/24000');
    const replacing = { ...writing, mode: 'FULL' as const, docDone: 24000 };
    expect(jobStatusText(replacing)).toBe('替换旧向量');
    expect(jobProgress(replacing)).toBeNull();
  });

  it('shows the result of a finished job', () => {
    const done = {
      ...base,
      mode: 'FULL' as const,
      status: 'SUCCEEDED' as const,
      tableTotal: 12,
      finishTime: '2026-12-29T16:05:12.345',
    };
    expect(jobStatusText(done)).toBe('全量重建完成（2026-12-29 16:05，12 张表）');
    expect(jobProgress(done)).toBe(100);

    expect(jobStatusText({ ...base, status: 'FAILED', errorMsg: 'SQLException: Access denied' })).toBe(
      '同步失败：SQLException: Access denied',
    );
    expect(jobStatusText({ ...base, status: 'FAILED' })).toBe('同步失败：未知原因');
    expect(jobStatusText(null)).toBe('尚未同步');
  });

  it('summarises what an incremental sync changed', () => {
    const synced = { ...base, mode: 'INCREMENTAL' as const, status: 'SUCCEEDED' as const, finishTime: '2026-12-30T09:00:00' };
    expect(jobStatusText({ ...synced, docsAdded: 5, docsReembedded: 2, docsMetaUpdated: 0, docsDeleted: 1 })).toBe(
      '同步完成：新增 5、重算 2、删除 1（2026-12-30 09:00）',
    );
    expect(jobStatusText(synced)).toBe('同步完成，没有变化（2026-12-30 09:00）');
  });

  it('formats backend times to minutes', () => {
    expect(formatJobTime('2026-12-29T09:03:00')).toBe('2026-12-29 09:03');
    expect(formatJobTime(null)).toBe('');
  });
});
