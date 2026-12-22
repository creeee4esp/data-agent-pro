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
package com.alibaba.cloud.ai.dataagent.service.graph.rewind;

import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * 回退路由的结果：回到哪个候选、给用户看的原因。
 */
@Getter
@AllArgsConstructor
public class RewindChoice {

	/** 路由出错或拿不准时给用户看的原因 */
	public static final String FALLBACK_REASON = "未能判断，从被打断的步骤继续";

	private final RewindCandidate candidate;

	private final String reason;

}
