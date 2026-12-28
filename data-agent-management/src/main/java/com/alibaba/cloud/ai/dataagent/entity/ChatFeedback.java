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
package com.alibaba.cloud.ai.dataagent.entity;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 用户对一轮回答的评分（rating spec 3.1）。每轮最多一条，改分时覆盖并把 version 加 1。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChatFeedback {

	private Long id;

	private String turnId;

	/** 这一轮最终那段执行的 Langfuse trace，Langfuse 关闭时为空 */
	private String traceId;

	/** 1～5 星 */
	private Integer score;

	private Integer version;

	/** 当前版本是否已写入 Langfuse */
	private Boolean langfuseSynced;

	private LocalDateTime createTime;

	private LocalDateTime updateTime;

}
