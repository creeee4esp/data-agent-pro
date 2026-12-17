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
 * 打回给模型重写时的统一说明文字（放进 {@code SqlRetryDto.reason}，由 sql-error-fixer prompt 的 error_message
 * 展示）。
 */
public final class SqlFeedback {

	/** 执行报错原文最多截取的长度。 */
	static final int MAX_ERROR_CHARS = 1000;

	private SqlFeedback() {
	}

	/** 校验未通过。 */
	public static String guardRejected(SqlCheckResult result) {
		StringBuilder sb = new StringBuilder("上一次 SQL 未通过安全校验：");
		for (SqlViolation violation : result.getViolations()) {
			sb.append("\n- [").append(violation.getCode()).append("] ").append(violation.getMessage());
		}
		return sb.append("\n请按以上原因改写，只输出一条只读查询。").toString();
	}

	/** 执行失败：数据库返回的异常原文，超长时截断。 */
	public static String executionFailed(Throwable error) {
		String message = error.getMessage();
		if (message == null || message.trim().isEmpty()) {
			message = error.getClass().getSimpleName();
		}
		if (message.length() > MAX_ERROR_CHARS) {
			message = message.substring(0, MAX_ERROR_CHARS) + "...";
		}
		return message;
	}

}
