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
 * 表和列的补充注释（schema annotation spec 5.1）。每个（数据源, 范围, 表, 列）一行。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder(toBuilder = true)
public class SchemaAnnotation {

	public static final String SCOPE_DATABASE = "DATABASE";

	public static final String SCOPE_TABLE = "TABLE";

	public static final String SCOPE_COLUMN = "COLUMN";

	public static final String SOURCE_LLM = "LLM";

	public static final String SOURCE_MANUAL = "MANUAL";

	public static final String STATUS_PENDING = "PENDING";

	public static final String STATUS_ACCEPTED = "ACCEPTED";

	public static final String STATUS_REJECTED = "REJECTED";

	public static final String STATUS_STALE = "STALE";

	private Long id;

	private Integer datasourceId;

	/** DATABASE / TABLE / COLUMN */
	private String scope;

	/** 表名；整个库为空字符串 */
	private String tableName;

	/** 列名；表和整个库为空字符串 */
	private String columnName;

	/** LLM / MANUAL */
	private String source;

	private String description;

	/** 逗号分隔 */
	private String synonyms;

	private String role;

	private String grain;

	/** HIGH / MEDIUM / LOW；人工编辑为空 */
	private String confidence;

	/** JSON 数组 */
	private String evidence;

	private String status;

	private String originalComment;

	private String structureHash;

	private String model;

	private Long jobId;

	private LocalDateTime createTime;

	private LocalDateTime updateTime;

}
