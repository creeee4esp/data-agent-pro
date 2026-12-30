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
 * 问答轮次：一个问题从提出到回答结束。只放身份、顺序、状态和关联，内容在 chat_turn_artifact。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChatTurn {

	private String id;

	private String sessionId;

	private Integer turnNo;

	private String question;

	/** {@link com.alibaba.cloud.ai.dataagent.enums.TurnStatus} 的名字 */
	private String status;

	/** 当前的图执行 ID，回退分叉后更新 */
	private String threadId;

	/** 最终那段 Langfuse trace，正常完成时写入 */
	private String traceId;

	private String parentTurnId;

	private String followUpType;

	/** 这一轮开始时智能体启用的数据源；没有启用的数据源、或者是升级前的轮次时为空 */
	private Integer datasourceId;

	private LocalDateTime createTime;

	private LocalDateTime finishTime;

}
