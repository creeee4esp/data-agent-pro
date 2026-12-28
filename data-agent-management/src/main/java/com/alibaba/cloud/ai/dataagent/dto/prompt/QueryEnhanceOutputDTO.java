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
package com.alibaba.cloud.ai.dataagent.dto.prompt;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

// 对应 模板query-enhancement.txt的输出；忽略未知字段：旧的 checkpoint 和模型输出里可能还有 expanded_queries
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class QueryEnhanceOutputDTO {

	@JsonProperty("understanding")
	@JsonPropertyDescription("对问题的理解，不超过 100 字：指代怎么消解、用了哪条业务知识、口径怎么定")
	private String understanding;

	// 经LLM重写后的 规范化查询
	@JsonProperty("canonical_query")
	@JsonPropertyDescription("对用户最终意图的单一、清晰的重写，包含绝对时间和解析后的业务术语")
	private String canonicalQuery;

	@JsonProperty("follow_up")
	@JsonPropertyDescription("相对之前某一轮的变化；多轮历史为(无)时为 null")
	private FollowUp followUp;

	@Data
	@NoArgsConstructor
	public static class FollowUp {

		@JsonProperty("based_on_turn")
		@JsonPropertyDescription("所依据的轮次号；与之前的轮次都无关或拿不准时为 null")
		private Integer basedOnTurn;

		@JsonPropertyDescription("相对那一轮的变化；没有变化时为空数组")
		private List<Change> changes;

		@JsonProperty("needs_new_data")
		@JsonPropertyDescription("是否明显需要那一轮选表以外的数据")
		private Boolean needsNewData;

		@JsonProperty("about_previous_result")
		@JsonPropertyDescription("是否只问那一轮的结果本身，不需要重新查数")
		private Boolean aboutPreviousResult;

	}

	@Data
	@NoArgsConstructor
	public static class Change {

		@JsonPropertyDescription("ADD_FILTER、REMOVE_FILTER、CHANGE_TIME、ADD_COMPARE、CHANGE_DIMENSION、ADD_METRIC、CHANGE_METRIC、CHANGE_SORT_LIMIT、NEW_TOPIC 之一")
		private String type;

		@JsonPropertyDescription("具体变化，一句话")
		private String value;

	}

}
