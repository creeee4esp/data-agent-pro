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
package com.alibaba.cloud.ai.dataagent.service.sql.guard;

/**
 * 一条违规：{@code code} 是稳定的英文编码（日志、测试用），{@code message} 是给大模型看的中文说明。
 */
public final class SqlViolation {

	public static final String EMPTY_SQL = "EMPTY_SQL";

	public static final String PARSE_ERROR = "PARSE_ERROR";

	public static final String MULTI_STATEMENT = "MULTI_STATEMENT";

	public static final String NOT_SELECT = "NOT_SELECT";

	public static final String WRITE_IN_QUERY = "WRITE_IN_QUERY";

	public static final String SELECT_INTO = "SELECT_INTO";

	public static final String LOCKING_READ = "LOCKING_READ";

	public static final String UNRESOLVED_PLACEHOLDER = "UNRESOLVED_PLACEHOLDER";

	public static final String NO_TABLES_BOUND = "NO_TABLES_BOUND";

	public static final String TABLE_NOT_ALLOWED = "TABLE_NOT_ALLOWED";

	private final String code;

	private final String message;

	public SqlViolation(String code, String message) {
		this.code = code;
		this.message = message;
	}

	public String getCode() {
		return code;
	}

	public String getMessage() {
		return message;
	}

}
