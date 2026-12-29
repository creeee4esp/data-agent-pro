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

/**
 * 数据源初始化后台任务（docs/specs/2026-12-29-schema-init-job-spec.md 第 5 节）的状态文字和进度。
 */

export type SchemaInitJobStatus = 'PENDING' | 'RUNNING' | 'SUCCEEDED' | 'FAILED';

export interface SchemaInitJob {
  id: number;
  datasourceId: number;
  agentId?: number | null;
  triggerType: 'MANUAL' | 'STARTUP' | 'TABLES_SAVED';
  /** INCREMENTAL 增量同步，FULL 全量重建 */
  mode?: 'INCREMENTAL' | 'FULL';
  status: SchemaInitJobStatus;
  /** 开始执行前为空 */
  phase?: 'READING' | 'WRITING' | null;
  tableTotal: number;
  tableDone: number;
  docTotal: number;
  docDone: number;
  docsAdded?: number;
  docsReembedded?: number;
  docsMetaUpdated?: number;
  docsDeleted?: number;
  errorMsg?: string | null;
  createTime?: string | null;
  startTime?: string | null;
  heartbeatTime?: string | null;
  finishTime?: string | null;
}

/** 任务还没结束（需要继续轮询） */
export function isJobActive(job: SchemaInitJob | null | undefined): boolean {
  return !!job && (job.status === 'PENDING' || job.status === 'RUNNING');
}

/** 新文档已全部写完，正在删除旧文档（只有全量重建有这一步） */
function isReplacing(job: SchemaInitJob): boolean {
  return (
    job.mode === 'FULL' &&
    job.status === 'RUNNING' &&
    job.phase === 'WRITING' &&
    job.docTotal > 0 &&
    job.docDone >= job.docTotal
  );
}

function percent(done: number, total: number): number {
  return Math.min(100, Math.round((done / total) * 100));
}

/**
 * 进度条百分比。返回 null 表示进度未知（排队中、刚开始、替换旧向量），显示不定进度条。
 * 读表和写向量各自从 0 到 100：写向量才是耗时的部分，合成一个数会让进度条长时间停在前半段。
 */
export function jobProgress(job: SchemaInitJob | null | undefined): number | null {
  if (!job) return null;
  if (job.status === 'SUCCEEDED') return 100;
  if (job.status !== 'RUNNING' || isReplacing(job)) return null;
  if (job.phase === 'WRITING') return job.docTotal > 0 ? percent(job.docDone, job.docTotal) : null;
  return job.tableTotal > 0 ? percent(job.tableDone, job.tableTotal) : null;
}

/** 后端时间（ISO 本地时间，如 2026-12-29T16:05:12.345）显示到分钟 */
export function formatJobTime(time: string | null | undefined): string {
  if (!time) return '';
  return time.replace('T', ' ').slice(0, 16);
}

/** 增量同步的结果：新增 a、重算 b、更新 c、删除 d；没有变化时返回 null */
function changeSummary(job: SchemaInitJob): string | null {
  const parts: string[] = [];
  if (job.docsAdded) parts.push(`新增 ${job.docsAdded}`);
  if (job.docsReembedded) parts.push(`重算 ${job.docsReembedded}`);
  if (job.docsMetaUpdated) parts.push(`更新 ${job.docsMetaUpdated}`);
  if (job.docsDeleted) parts.push(`删除 ${job.docsDeleted}`);
  return parts.length ? parts.join('、') : null;
}

/** 任务状态的一行文字 */
export function jobStatusText(job: SchemaInitJob | null | undefined): string {
  if (!job) return '尚未同步';
  const full = job.mode === 'FULL';
  switch (job.status) {
    case 'PENDING':
      return '排队中';
    case 'RUNNING':
      if (isReplacing(job)) return '替换旧向量';
      if (job.phase === 'WRITING') return `${full ? '写入向量' : '同步变化'} ${job.docDone}/${job.docTotal}`;
      return job.tableTotal > 0 ? `读取表结构 ${job.tableDone}/${job.tableTotal}` : '读取表结构';
    case 'SUCCEEDED': {
      const time = formatJobTime(job.finishTime);
      if (full) return `全量重建完成${time ? `（${time}，${job.tableTotal} 张表）` : ''}`;
      const summary = changeSummary(job);
      const suffix = time ? `（${time}）` : '';
      return summary ? `同步完成：${summary}${suffix}` : `同步完成，没有变化${suffix}`;
    }
    case 'FAILED':
      return `${full ? '全量重建' : '同步'}失败：${job.errorMsg || '未知原因'}`;
    default:
      return '';
  }
}
