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
package com.alibaba.cloud.ai.dataagent.connector.ddl;

import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.DatabaseInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ForeignKeyInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.ResultSetBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.SchemaInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;
import com.alibaba.cloud.ai.dataagent.util.SqlUtil;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public abstract class AbstractJdbcDdl implements Ddl {

	public abstract List<DatabaseInfoBO> showDatabases(Connection connection);

	public abstract List<SchemaInfoBO> showSchemas(Connection connection);

	public abstract List<TableInfoBO> showTables(Connection connection, String schema, String tablePattern);

	public abstract List<TableInfoBO> fetchTables(Connection connection, String schema, List<String> tables);

	public abstract List<ColumnInfoBO> showColumns(Connection connection, String schema, String table);

	/**
	 * 读出多张表的列，结果和逐表调用 {@link #showColumns} 一致。默认在同一个连接上逐表调用；MySQL、PostgreSQL 改为按批查系统表。
	 * @return 表名 → 列（按 {@code tables} 的顺序，每张表都有一项，没有列的表为空列表）
	 */
	public Map<String, List<ColumnInfoBO>> showColumnsOfTables(Connection connection, String schema,
			List<String> tables) {
		Map<String, List<ColumnInfoBO>> result = new LinkedHashMap<>();
		for (String table : tables) {
			result.put(table, showColumns(connection, schema, table));
		}
		return result;
	}

	/** 系统表查询按批放进 IN 条件的表数 */
	protected static final int COLUMN_QUERY_BATCH_SIZE = 500;

	/** 字符串常量里的单引号、反斜杠转义（MySQL、PostgreSQL 通用写法：单引号写两遍；反斜杠由调用方按方言决定）。 */
	protected static String quoteLiteral(String value, boolean escapeBackslash) {
		String escaped = escapeBackslash ? value.replace("\\", "\\\\") : value;
		return "'" + escaped.replace("'", "''") + "'";
	}

	/** 给每张表预先放一个空列表，保证结果里每张表都有一项且顺序和请求一致 */
	protected static Map<String, List<ColumnInfoBO>> emptyColumnMap(List<String> tables) {
		Map<String, List<ColumnInfoBO>> result = new LinkedHashMap<>();
		for (String table : tables) {
			result.put(table, new ArrayList<>());
		}
		return result;
	}

	public abstract List<ForeignKeyInfoBO> showForeignKeys(Connection connection, String schema, List<String> tables);

	public abstract List<String> sampleColumn(Connection connection, String schema, String table, String column);

	public abstract ResultSetBO scanTable(Connection connection, String schema, String table);

	public String getSelectSql(String typeName, String tableName, String columnNames, int limit) {
		return SqlUtil.buildSelectSql(typeName, tableName, columnNames, limit);
	}

}
