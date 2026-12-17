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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 一次校验的结果：没有违规即通过。
 */
public final class SqlCheckResult {

	private final List<SqlViolation> violations;

	public SqlCheckResult(List<SqlViolation> violations) {
		this.violations = violations == null ? Collections.<SqlViolation>emptyList()
				: Collections.unmodifiableList(new ArrayList<>(violations));
	}

	public static SqlCheckResult ok() {
		return new SqlCheckResult(Collections.<SqlViolation>emptyList());
	}

	public static SqlCheckResult reject(String code, String message) {
		return new SqlCheckResult(Collections.singletonList(new SqlViolation(code, message)));
	}

	public boolean passed() {
		return violations.isEmpty();
	}

	public List<SqlViolation> getViolations() {
		return violations;
	}

}
