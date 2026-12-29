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

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 数据源初始化任务（schema init job spec 3.1）。每次初始化一行，保留历史。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SchemaInitJob {

	private Long id;

	private Integer datasourceId;

	/** 发起任务的智能体 */
	private Long agentId;

	/** {@link com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus.Trigger} */
	private String triggerType;

	/** {@link com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus.Mode} */
	private String mode;

	/** {@link com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus} */
	private String status;

	/** {@link com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus.Phase}，开始执行前为空 */
	private String phase;

	private Integer tableTotal;

	private Integer tableDone;

	private Integer docTotal;

	private Integer docDone;

	/** 新增的文档数 */
	private Integer docsAdded;

	/** 文本变了、重新生成向量的文档数 */
	private Integer docsReembedded;

	/** 只改 metadata 的文档数 */
	private Integer docsMetaUpdated;

	/** 删除的文档数 */
	private Integer docsDeleted;

	private String errorMsg;

	/** 任务未结束时等于 datasourceId，结束后为空；唯一索引保证一个数据源只有一个未结束的任务 */
	@JsonIgnore
	private Integer activeKey;

	private LocalDateTime createTime;

	private LocalDateTime startTime;

	private LocalDateTime heartbeatTime;

	private LocalDateTime finishTime;

}
