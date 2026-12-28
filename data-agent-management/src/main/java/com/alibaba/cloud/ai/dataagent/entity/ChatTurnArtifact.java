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
 * 轮次产物：一轮最终采用的计划、选表、SQL、结果等。每个（轮次, 类型, 步骤）只有一份，后写入的覆盖先写入的。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ChatTurnArtifact {

	private Long id;

	private String turnId;

	/** {@link com.alibaba.cloud.ai.dataagent.enums.ArtifactKind} 的名字 */
	private String kind;

	/** 计划步骤号；0 表示整轮级别 */
	private Integer stepNo;

	private Integer payloadVersion;

	/** JSON 文本，结构由 kind 和 payloadVersion 决定 */
	private String payload;

	private LocalDateTime updateTime;

}
