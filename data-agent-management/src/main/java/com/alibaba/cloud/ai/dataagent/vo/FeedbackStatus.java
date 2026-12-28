/*
 * Copyright 2026 the original author or authors.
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
package com.alibaba.cloud.ai.dataagent.vo;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一轮的评分状态（rating spec 4.1）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class FeedbackStatus {

	/** 会话里最新一轮的 ID；会话里还没有轮次时为 null */
	private String turnId;

	/** 这一轮能不能打分（最新的一轮，而且已经完成） */
	private boolean ratable;

	/** 已打的分，没打时为 null */
	private Integer score;

}
