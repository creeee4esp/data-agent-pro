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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

class SqlGuardTest {

	private static final List<String> TABLES = Arrays.asList("trade_order", "user_info");

	private static String code(SqlCheckResult result) {
		return result.passed() ? null : result.getViolations().get(0).getCode();
	}

	@Test
	void plainSelectOnBoundTablesPasses() {
		SqlCheckResult result = SqlGuard.check(
				"SELECT u.user_name, SUM(o.pay_amount) FROM trade_order o JOIN user_info u ON u.user_id = o.buyer_id "
						+ "GROUP BY u.user_name",
				"MySQL", TABLES);

		assertThat(result.passed()).isTrue();
	}

	@Test
	void cteAndSubqueryAliasesAreNotTables() {
		SqlCheckResult result = SqlGuard
			.check("WITH t AS (SELECT buyer_id, COUNT(*) c FROM trade_order GROUP BY buyer_id) "
					+ "SELECT x.c FROM (SELECT c FROM t) x", "MySQL", TABLES);

		assertThat(result.passed()).isTrue();
	}

	@Test
	void quotedAndQualifiedTableNamesMatchCaseInsensitively() {
		assertThat(SqlGuard.check("SELECT 1 FROM `shop`.`Trade_Order`", "MySQL", TABLES).passed()).isTrue();
		assertThat(SqlGuard.check("SELECT 1 FROM \"public\".\"user_info\"", "PostgreSQL", TABLES).passed()).isTrue();
	}

	@Test
	void unboundTableIsRejected() {
		SqlCheckResult result = SqlGuard.check("SELECT * FROM trade_order o JOIN hr_salary s ON s.user_id = o.buyer_id",
				"MySQL", TABLES);

		assertThat(code(result)).isEqualTo(SqlViolation.TABLE_NOT_ALLOWED);
		assertThat(result.getViolations().get(0).getMessage()).contains("hr_salary").doesNotContain("trade_order");
	}

	@Test
	void noBoundTablesRejectsEverything() {
		assertThat(code(SqlGuard.check("SELECT 1 FROM trade_order", "MySQL", Collections.<String>emptyList())))
			.isEqualTo(SqlViolation.NO_TABLES_BOUND);
	}

	@Test
	void nullAllowedTablesSkipsWhitelist() {
		assertThat(SqlGuard.check("SELECT 1 FROM anything", "MySQL", null).passed()).isTrue();
	}

	@Test
	void writeStatementsAreRejected() {
		assertThat(code(SqlGuard.check("DELETE FROM trade_order", "MySQL", TABLES))).isEqualTo(SqlViolation.NOT_SELECT);
		assertThat(code(SqlGuard.check("UPDATE trade_order SET pay_amount = 0", "MySQL", TABLES)))
			.isEqualTo(SqlViolation.NOT_SELECT);
		assertThat(code(SqlGuard.check("DROP TABLE trade_order", "MySQL", TABLES))).isEqualTo(SqlViolation.NOT_SELECT);
	}

	@Test
	void multipleStatementsAreRejected() {
		assertThat(code(SqlGuard.check("SELECT 1 FROM trade_order; DROP TABLE trade_order", "MySQL", TABLES)))
			.isEqualTo(SqlViolation.MULTI_STATEMENT);
	}

	@Test
	void trailingSemicolonIsOneStatement() {
		assertThat(SqlGuard.check("SELECT ';' AS marker FROM trade_order;", "MySQL", TABLES).passed()).isTrue();
	}

	@Test
	void writableCteIsRejected() {
		SqlCheckResult result = SqlGuard.check(
				"WITH d AS (DELETE FROM trade_order RETURNING order_id) SELECT order_id FROM d", "PostgreSQL", TABLES);

		assertThat(result.passed()).isFalse();
	}

	@Test
	void selectIntoAndLockingReadsAreRejected() {
		assertThat(code(SqlGuard.check("SELECT * FROM trade_order INTO OUTFILE '/tmp/x'", "MySQL", TABLES)))
			.isEqualTo(SqlViolation.SELECT_INTO);
		assertThat(code(SqlGuard.check("SELECT * FROM trade_order FOR UPDATE", "MySQL", TABLES)))
			.isEqualTo(SqlViolation.LOCKING_READ);
		assertThat(code(SqlGuard.check("SELECT * FROM trade_order LOCK IN SHARE MODE", "MySQL", TABLES)))
			.isEqualTo(SqlViolation.LOCKING_READ);
	}

	@Test
	void unresolvedPlaceholderIsRejectedButLiteralAndJsonOperatorAreNot() {
		assertThat(code(SqlGuard.check("SELECT * FROM user_info WHERE user_id = ?", "MySQL", TABLES)))
			.isEqualTo(SqlViolation.UNRESOLVED_PLACEHOLDER);
		assertThat(SqlGuard.check("SELECT '?' AS marker FROM user_info", "MySQL", TABLES).passed()).isTrue();
		assertThat(SqlGuard.check("SELECT payload ? 'customer_id' FROM user_info", "PostgreSQL", TABLES).passed())
			.isTrue();
	}

	@Test
	void unparsableAndEmptySqlAreRejected() {
		assertThat(code(SqlGuard.check("SELEC FROM", "MySQL", TABLES))).isEqualTo(SqlViolation.PARSE_ERROR);
		assertThat(code(SqlGuard.check("  ", "MySQL", TABLES))).isEqualTo(SqlViolation.EMPTY_SQL);
	}

	@Test
	void findWriteViolationIsLenientOnParseErrors() {
		assertThat(SqlGuard.findWriteViolation("SELECT 1", "MySQL")).isEmpty();
		assertThat(SqlGuard.findWriteViolation("DELETE FROM t", "MySQL")).isPresent();
		assertThat(SqlGuard.findWriteViolation("SELECT 1; SELECT 2", "MySQL")).isPresent();
		assertThat(SqlGuard.findWriteViolation("SELEC FROM", "MySQL")).isEmpty();
	}

	@Test
	void feedbackListsViolationsAndTruncatesExecutionErrors() {
		String rejected = SqlFeedback
			.guardRejected(SqlCheckResult.reject(SqlViolation.TABLE_NOT_ALLOWED, "引用了不允许访问的表：hr_salary。"));
		assertThat(rejected).contains("未通过安全校验", "[TABLE_NOT_ALLOWED]", "hr_salary");

		StringBuilder longMessage = new StringBuilder();
		for (int i = 0; i < 2000; i++) {
			longMessage.append('x');
		}
		String failed = SqlFeedback.executionFailed(new IllegalStateException(longMessage.toString()));
		assertThat(failed).startsWith("xxx").endsWith("...");
		assertThat(failed.length()).isLessThan(1100);
		assertThat(SqlFeedback.executionFailed(new IllegalStateException())).contains("IllegalStateException");
	}

}
