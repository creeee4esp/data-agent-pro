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
package com.alibaba.cloud.ai.dataagent.service.annotation;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型输出的结构（schema annotation spec 4.3、4.6）。
 */
public final class AnnotationOutput {

	private AnnotationOutput() {
	}

	/** 一张表（或宽表的一批列）的输出 */
	@Data
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class TableResult {

		private TablePart table;

		private List<ColumnPart> columns = new ArrayList<>();

	}

	@Data
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class TablePart {

		private String description;

		private String grain;

		private List<String> synonyms = new ArrayList<>();

		private List<String> evidence = new ArrayList<>();

	}

	@Data
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class ColumnPart {

		private String name;

		private String description;

		private String role;

		private List<String> synonyms = new ArrayList<>();

		private List<String> evidence = new ArrayList<>();

	}

	/** 库级推断 */
	@Data
	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class DatabaseResult {

		private String domain;

		private List<String> conventions = new ArrayList<>();

		private Map<String, String> abbreviations = new LinkedHashMap<>();

	}

}
