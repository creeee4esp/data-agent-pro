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
import { applyLatest, rated, ratingView, type RatingState } from './rating';

const unrated: RatingState = { turnId: 't1', score: null, collapsed: false, dismissed: false };

describe('rating helpers', () => {
  it('shows nothing when the latest turn cannot be rated', () => {
    expect(applyLatest(unrated, { turnId: 't2', ratable: false, score: null }, true)).toBeNull();
    expect(applyLatest(null, { turnId: null, ratable: false, score: null }, false)).toBeNull();
  });

  it('starts collapsed when the turn is already rated, e.g. after a refresh', () => {
    const state = applyLatest(null, { turnId: 't1', ratable: true, score: 4 }, false);
    expect(state).toEqual({ turnId: 't1', score: 4, collapsed: true, dismissed: false });
    expect(ratingView(state, false)).toBe('collapsed');
  });

  it('keeps a dismissal for the same turn on this page, but not after a refresh or for a new turn', () => {
    const dismissed = { ...unrated, dismissed: true };
    expect(applyLatest(dismissed, { turnId: 't1', ratable: true, score: null }, true)?.dismissed).toBe(true);
    expect(applyLatest(dismissed, { turnId: 't1', ratable: true, score: null }, false)?.dismissed).toBe(false);
    expect(applyLatest(dismissed, { turnId: 't2', ratable: true, score: null }, true)?.dismissed).toBe(false);
  });

  it('maps the state to what the bar shows', () => {
    expect(ratingView(null, false)).toBe('hidden');
    expect(ratingView(unrated, false)).toBe('unrated');
    expect(ratingView(unrated, true)).toBe('hidden');
    expect(ratingView({ ...unrated, dismissed: true }, false)).toBe('hidden');
    expect(ratingView({ ...unrated, score: 3, collapsed: false }, false)).toBe('editing');
  });

  it('collapses after rating', () => {
    expect(rated({ ...unrated, score: 2, collapsed: false }, 5)).toEqual({
      turnId: 't1',
      score: 5,
      collapsed: true,
      dismissed: false,
    });
  });
});
