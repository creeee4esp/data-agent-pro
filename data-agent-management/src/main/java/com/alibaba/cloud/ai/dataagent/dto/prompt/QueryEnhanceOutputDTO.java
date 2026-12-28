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

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

// 对应 模板query-enhancement.txt的输出
@Data
@NoArgsConstructor
public class QueryEnhanceOutputDTO {

	// 经LLM重写后的 规范化查询
	@JsonProperty("canonical_query")
	@JsonPropertyDescription("对用户最终意图的单一、清晰的重写，包含绝对时间和解析后的业务术语")
	private String canonicalQuery;

	// 基于canonicalQuery的扩展查询
	@JsonProperty("expanded_queries")
	@JsonPropertyDescription("基于完整信息的扩展问题表述")
	private List<String> expandedQueries;

	@JsonProperty("frame")
	@JsonPropertyDescription("canonical_query 的分析框架：指标、维度、过滤条件、时间范围、对比基准")
	private Frame frame;

	@JsonProperty("follow_up")
	@JsonPropertyDescription("相对追问候选中某一轮的变化；追问候选为(无)时为 null")
	private FollowUp followUp;

	@Data
	@NoArgsConstructor
	public static class Frame {

		@JsonPropertyDescription("要计算的指标")
		private List<String> metrics;

		@JsonPropertyDescription("分组维度")
		private List<String> dimensions;

		@JsonPropertyDescription("过滤条件，每条一句话，例如“地区 = 华东”")
		private List<String> filters;

		@JsonProperty("time_range")
		@JsonPropertyDescription("时间范围，使用绝对日期；没有时为 null")
		private TimeRange timeRange;

		@JsonProperty("compare_to")
		@JsonPropertyDescription("对比基准，例如“2024 年同期”；没有时为 null")
		private String compareTo;

	}

	@Data
	@NoArgsConstructor
	public static class TimeRange {

		@JsonPropertyDescription("开始日期，yyyy-MM-dd")
		private String from;

		@JsonPropertyDescription("结束日期（含），yyyy-MM-dd")
		private String to;

	}

	@Data
	@NoArgsConstructor
	public static class FollowUp {

		@JsonProperty("based_on_turn")
		@JsonPropertyDescription("所依据的候选轮次号；与候选都无关或拿不准时为 null")
		private Integer basedOnTurn;

		@JsonPropertyDescription("相对那一轮的变化；没有变化时为空数组")
		private List<Change> changes;

		@JsonProperty("needs_new_data")
		@JsonPropertyDescription("是否明显需要候选所列的表以外的数据")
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
