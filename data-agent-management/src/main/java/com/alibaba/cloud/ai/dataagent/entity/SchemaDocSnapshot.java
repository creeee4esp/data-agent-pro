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
 * 数据源向量文档的结构快照（incremental sync spec 4.1）：每个表、列文档一行，记录上次同步时的状态。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class SchemaDocSnapshot {

	private Long id;

	private Integer datasourceId;

	/** TABLE / COLUMN（与文档 metadata 里的 vectorType 相同） */
	private String docType;

	private String tableName;

	/** 列名；表文档为空字符串 */
	private String columnName;

	/** 向量库里的文档 ID */
	private String docId;

	/** 存储文本的 SHA-256 */
	private String textHash;

	/** 结构 metadata 的 SHA-256 */
	private String metaHash;

	/** 生成向量的 Embedding 模型 */
	private String embeddingModel;

	private LocalDateTime updateTime;

}
