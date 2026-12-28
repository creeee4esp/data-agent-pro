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
package com.alibaba.cloud.ai.dataagent.enums;

public enum GraphEventType {

	NODE_OUTPUT,

	FINAL_ANSWER,

	HUMAN_FEEDBACK_REQUIRED,

	/** 用户暂停了运行：nodeName 是被打断的节点，stepId / attempt 是它已输出的那段内容（没有输出时为空） */
	PAUSED,

	/** 恢复请求找不到暂停记录（已超时作废、被新问题作废，或已经恢复过） */
	PAUSE_EXPIRED,

	/**
	 * 恢复开始：nodeName 是从哪个节点重跑，stepId 是前端从哪一步开始删（含，可空），text 是回退原因（不回退时为空），threadId 是之后使用的
	 * threadId（回退时会换成新的）
	 */
	RESUMED,

	/** 新问题创建了轮次：turnId、turnNo 有值。前端之后保存这一轮的消息时带上 turnId */
	TURN_STARTED

}
