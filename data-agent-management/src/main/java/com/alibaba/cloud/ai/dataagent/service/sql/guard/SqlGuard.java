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
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import com.alibaba.cloud.ai.dataagent.util.SqlUtil;
import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLVariantRefExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLMergeStatement;
import com.alibaba.druid.sql.ast.statement.SQLReplaceStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlSelectQueryBlock;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.alibaba.druid.sql.visitor.SchemaStatVisitor;
import com.alibaba.druid.stat.TableStat;

/**
 * SQL 校验中心：模型生成的 SQL 在交给数据库之前，统一在这里检查。
 * <ol>
 * <li>能解析，且只有一条语句；</li>
 * <li>是只读查询：SELECT / WITH ... SELECT，子查询和 CTE 里也不能有写操作，不能 SELECT INTO、FOR UPDATE；</li>
 * <li>没有未替换的 {@code ?} 占位符；</li>
 * <li>只访问智能体绑定的表（白名单为空时一律拒绝）。</li>
 * </ol>
 * 纯函数，不依赖 Spring 容器。
 */
public final class SqlGuard {

	/** 解析报错信息截取的长度。 */
	private static final int MAX_PARSE_MESSAGE = 300;

	private SqlGuard() {
	}

	/**
	 * 完整校验（SqlGuardNode 使用）：解析失败也算违规。
	 * @param allowedTables 智能体绑定的表；传 {@code null} 表示不做白名单检查
	 */
	public static SqlCheckResult check(String sql, String dialect, Collection<String> allowedTables) {
		if (sql == null || sql.trim().isEmpty()) {
			return SqlCheckResult.reject(SqlViolation.EMPTY_SQL, "没有生成 SQL。");
		}
		DbType dbType = SqlUtil.resolveDbType(dialect);
		List<SQLStatement> statements;
		try {
			statements = SQLUtils.parseStatements(sql, dbType);
		}
		catch (RuntimeException e) {
			return SqlCheckResult.reject(SqlViolation.PARSE_ERROR, "SQL 无法解析：" + truncate(e.getMessage()));
		}
		Optional<SqlViolation> structural = checkReadOnly(statements);
		if (structural.isPresent()) {
			return new SqlCheckResult(Collections.singletonList(structural.get()));
		}
		SQLStatement statement = statements.get(0);
		if (containsUnresolvedPlaceholder(statement)) {
			return SqlCheckResult.reject(SqlViolation.UNRESOLVED_PLACEHOLDER, "SQL 中有未替换的 ? 参数占位符，请用当前步骤或前序结果里的具体值替换。");
		}
		if (allowedTables == null) {
			return SqlCheckResult.ok();
		}
		if (allowedTables.isEmpty()) {
			return SqlCheckResult.reject(SqlViolation.NO_TABLES_BOUND, "当前智能体没有绑定任何数据表，不能执行 SQL。");
		}
		Set<String> allowed = new LinkedHashSet<>();
		for (String table : allowedTables) {
			allowed.add(normalizeTable(table));
		}
		List<String> denied = new ArrayList<>();
		for (String table : referencedTables(statement, dbType)) {
			if (!allowed.contains(normalizeTable(table))) {
				denied.add(table);
			}
		}
		if (!denied.isEmpty()) {
			return SqlCheckResult.reject(SqlViolation.TABLE_NOT_ALLOWED,
					"引用了不允许访问的表：" + String.join("、", denied) + "。只能使用 Schema 中列出的表。");
		}
		return SqlCheckResult.ok();
	}

	/**
	 * 执行前的兜底检查（SqlExecutor 使用）：只拦写操作和多语句；解析失败放行，交给数据库只读连接兜底，避免误伤系统内部 SQL 和方言语法。
	 * @return 违规说明；通过时为空
	 */
	public static Optional<String> findWriteViolation(String sql, String dialect) {
		List<SQLStatement> statements;
		try {
			statements = SQLUtils.parseStatements(sql, SqlUtil.resolveDbType(dialect));
		}
		catch (RuntimeException e) {
			return Optional.empty();
		}
		return checkReadOnly(statements).map(SqlViolation::getMessage);
	}

	private static Optional<SqlViolation> checkReadOnly(List<SQLStatement> statements) {
		if (statements.size() != 1) {
			return Optional
				.of(new SqlViolation(SqlViolation.MULTI_STATEMENT, "包含 " + statements.size() + " 条语句，只能输出一条 SQL。"));
		}
		SQLStatement statement = statements.get(0);
		if (!(statement instanceof SQLSelectStatement)) {
			return Optional.of(new SqlViolation(SqlViolation.NOT_SELECT, "只允许只读查询（SELECT 或 WITH ... SELECT）。"));
		}
		ReadOnlyVisitor visitor = new ReadOnlyVisitor();
		statement.accept(visitor);
		return Optional.ofNullable(visitor.violation);
	}

	private static boolean containsUnresolvedPlaceholder(SQLStatement statement) {
		boolean[] found = { false };
		statement.accept(new SQLASTVisitorAdapter() {
			@Override
			public boolean visit(SQLVariantRefExpr variant) {
				if ("?".equals(variant.getName())) {
					found[0] = true;
				}
				return !found[0];
			}
		});
		return found[0];
	}

	/** 语句里引用的物理表（不含 CTE 名、子查询别名），保持出现顺序。 */
	static List<String> referencedTables(SQLStatement statement, DbType dbType) {
		SchemaStatVisitor visitor = SQLUtils.createSchemaStatVisitor(dbType);
		statement.accept(visitor);
		List<String> tables = new ArrayList<>();
		for (TableStat.Name name : visitor.getTables().keySet()) {
			tables.add(name.getName());
		}
		return tables;
	}

	/** 去掉引号和库名前缀、转小写：{@code `db`.`Trade_Order`} → {@code trade_order}。 */
	static String normalizeTable(String table) {
		String name = table.trim();
		int dot = name.lastIndexOf('.');
		if (dot >= 0) {
			name = name.substring(dot + 1);
		}
		return SQLUtils.normalize(name).toLowerCase(Locale.ROOT);
	}

	private static String truncate(String message) {
		if (message == null) {
			return "";
		}
		return message.length() <= MAX_PARSE_MESSAGE ? message : message.substring(0, MAX_PARSE_MESSAGE) + "...";
	}

	/** 在只读语句内部找写操作和加锁、写入类子句。 */
	private static final class ReadOnlyVisitor extends SQLASTVisitorAdapter {

		private SqlViolation violation;

		private boolean write() {
			violation = new SqlViolation(SqlViolation.WRITE_IN_QUERY, "查询中不能包含 INSERT、UPDATE、DELETE 等写操作。");
			return false;
		}

		@Override
		public boolean visit(SQLInsertStatement x) {
			return write();
		}

		@Override
		public boolean visit(SQLUpdateStatement x) {
			return write();
		}

		@Override
		public boolean visit(SQLDeleteStatement x) {
			return write();
		}

		@Override
		public boolean visit(SQLMergeStatement x) {
			return write();
		}

		@Override
		public boolean visit(SQLReplaceStatement x) {
			return write();
		}

		@Override
		public boolean visit(SQLSelectQueryBlock x) {
			if (x.getInto() != null) {
				violation = new SqlViolation(SqlViolation.SELECT_INTO, "不能使用 SELECT ... INTO（写入表或文件）。");
				return false;
			}
			boolean lockInShareMode = x instanceof MySqlSelectQueryBlock
					&& ((MySqlSelectQueryBlock) x).isLockInShareMode();
			if (x.isForUpdate() || x.isForShare() || lockInShareMode) {
				violation = new SqlViolation(SqlViolation.LOCKING_READ, "不能使用 FOR UPDATE、LOCK IN SHARE MODE 等加锁读。");
				return false;
			}
			return violation == null;
		}

	}

}
