/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.dataagent.service.graph;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 暂停请求的结果。
 */
@Getter
@AllArgsConstructor
public class PauseResult {

	public enum Status {

		/** 已暂停（或之前已经暂停过），{@link #getRun()} 是暂停记录 */
		PAUSED,

		/** 这个 threadId 当前没有在运行 */
		NOT_RUNNING,

		/** 正停在计划审批上，图本来就停着 */
		AWAITING_HUMAN_FEEDBACK,

		/** 还没有任何 checkpoint（刚开始运行）或已经跑完，没法从断点恢复；运行不受影响 */
		NOT_PAUSABLE

	}

	private final Status status;

	private final PausedRun run;

	public static PauseResult of(Status status) {
		return new PauseResult(status, null);
	}

	public static PauseResult paused(PausedRun run) {
		return new PauseResult(Status.PAUSED, run);
	}

}
