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
 * 注释生成任务（schema annotation spec 5.2）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SchemaAnnotationJob {

	public static final String SCOPE_MISSING = "MISSING";

	public static final String SCOPE_ALL = "ALL";

	public static final String SCOPE_TABLES = "TABLES";

	private Long id;

	private Integer datasourceId;

	/** MISSING / ALL / TABLES */
	private String scope;

	/** 指定的表名（JSON 数组） */
	private String tables;

	private Boolean hideComments;

	private Boolean autoAcceptHigh;

	private String model;

	/** PENDING / RUNNING / SUCCEEDED / FAILED */
	private String status;

	/** PROFILING / INFERRING / GENERATING / UNIFYING */
	private String phase;

	private Integer tableTotal;

	private Integer tableDone;

	private Integer tablesFailed;

	private Integer annotationsWritten;

	private String errorMsg;

	private String errorDetail;

	@JsonIgnore
	private Integer activeKey;

	private LocalDateTime createTime;

	private LocalDateTime startTime;

	private LocalDateTime heartbeatTime;

	private LocalDateTime finishTime;

}
