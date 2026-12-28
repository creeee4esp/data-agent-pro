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

import type { FeedbackStatus } from '../services/chat/index';

/** 一个会话里打分框的状态（rating spec 第 5 节），不持久化 */
export interface RatingState {
  /** 能打分的那一轮（会话里最新的已完成轮次） */
  turnId: string;
  /** 已打的分，没打时为 null */
  score: number | null;
  /** 已打分时是否收起 */
  collapsed: boolean;
  /** 用户点了关闭：当前页面不再显示，刷新或切回会话后重新显示 */
  dismissed: boolean;
}

export type RatingView = 'hidden' | 'unrated' | 'collapsed' | 'editing';

/**
 * 后端返回最新一轮的评分状态后，算出新的打分框状态。同一轮保留"已关闭"，换了一轮就重新开始。
 * @param keepDismissed 同一个页面里重新查询时为 true（例如一次运行结束后），刷新、切回会话时为 false
 */
export function applyLatest(
  previous: RatingState | null,
  latest: FeedbackStatus,
  keepDismissed: boolean,
): RatingState | null {
  if (!latest.ratable || !latest.turnId) return null;
  const sameTurn = previous?.turnId === latest.turnId;
  return {
    turnId: latest.turnId,
    score: latest.score,
    collapsed: latest.score !== null,
    dismissed: keepDismissed && sameTurn ? previous!.dismissed : false,
  };
}

/** 打分框现在该显示成什么：运行中、暂停中、等待审批时不显示 */
export function ratingView(state: RatingState | null, busy: boolean): RatingView {
  if (!state || busy) return 'hidden';
  if (state.score === null) return state.dismissed ? 'hidden' : 'unrated';
  return state.collapsed ? 'collapsed' : 'editing';
}

/** 提交成功：记下分数并收起 */
export function rated(state: RatingState, score: number): RatingState {
  return { ...state, score, collapsed: true, dismissed: false };
}
