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
package com.alibaba.cloud.ai.dataagent.dto.schema;

import java.util.List;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@NoArgsConstructor
public class SchemaDTO {

	private String name;

	private String description;

	private Integer tableCount;

	private List<TableDTO> table;

	private List<String> foreignKeys;

	/** JOIN 提示（外键多跳补全的路径，每条形如 a.x = b.y）；未开启补全时为空。 */
	private List<String> joinHints;

	/** 选表节点给出的选表原因（为什么选这些表、怎么关联），写进 SCHEMA 产物，供后面的轮次参考；没有时为空。 */
	@JsonInclude(JsonInclude.Include.NON_NULL)
	private String selectionReason;

	@Override
	public String toString() {
		return "SchemaDTO{" + "name='" + name + '\'' + ", description='" + description + '\'' + ", tableCount="
				+ tableCount + ", table=" + table + ", foreignKeys=" + foreignKeys + ", joinHints=" + joinHints
				+ ", selectionReason='" + selectionReason + '\'' + '}';
	}

}
