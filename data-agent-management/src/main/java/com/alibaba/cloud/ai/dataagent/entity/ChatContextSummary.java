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
package com.alibaba.cloud.ai.dataagent.entity;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 多轮上下文摘要：每个会话一行（表 chat_context_summary）。
 * <p>
 * 摘要覆盖第 1～{@code coveredUntilTurnNo}
 * 轮（chat_turn.turn_no，含）；之后的已完成轮次以原文进入上下文。{@code version} 用于乐观锁， {@code leaseToken} /
 * {@code leaseUntil} 保证同一会话同时只有一个摘要任务。
 */
@Data
@NoArgsConstructor
public class ChatContextSummary {

	private String conversationId;

	private String summary;

	private int coveredUntilTurnNo;

	private int version;

	private String leaseToken;

	private LocalDateTime leaseUntil;

	private LocalDateTime updateTime;

}
