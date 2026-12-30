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

import com.alibaba.cloud.ai.dataagent.bo.schema.ColumnInfoBO;
import com.alibaba.cloud.ai.dataagent.bo.schema.TableInfoBO;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 注释模块的小规则（schema annotation spec 第 3、4.8、5.1 节）：原注释质量、结构哈希、置信度。
 */
public final class AnnotationRules {

	public static final String HIGH = "HIGH";

	public static final String MEDIUM = "MEDIUM";

	public static final String LOW = "LOW";

	/** 无用的原注释：纯数字、字段N、备用、预留、test、temp 一类 */
	private static final Pattern USELESS_COMMENT = Pattern.compile(
			"(?i)\\d+|字段\\s*\\d*|列\\s*\\d+|备用\\S*|预留\\S*|保留\\S*|test\\S*|temp\\S*|tmp\\S*|todo|无|null|none|n/?a|-+|\\?+");

	private AnnotationRules() {
	}

	/** 原注释视为缺失：为空、和名字相同（忽略大小写和下划线）、无用的占位词、少于 2 个字符。 */
	public static boolean commentMissing(String name, String comment) {
		if (comment == null) {
			return true;
		}
		String text = comment.strip();
		if (text.length() < 2) {
			return true;
		}
		String normalizedName = name == null ? "" : name.replace("_", "").toLowerCase(Locale.ROOT);
		if (text.replace("_", "").replace(" ", "").toLowerCase(Locale.ROOT).equals(normalizedName)) {
			return true;
		}
		return USELESS_COMMENT.matcher(text).matches();
	}

	/** 表级结构哈希：表名 + 原表注释 + 全部列名和类型。 */
	public static String tableHash(TableInfoBO table) {
		StringBuilder text = new StringBuilder("T\u0000").append(table.getName())
			.append('\u0000')
			.append(Objects.toString(table.getDescription(), ""));
		if (table.getColumns() != null) {
			for (ColumnInfoBO column : table.getColumns()) {
				text.append('\u0000')
					.append(column.getName())
					.append(':')
					.append(Objects.toString(column.getType(), ""));
			}
		}
		return sha256(text.toString());
	}

	/** 列级结构哈希：表名 + 列名 + 类型 + 原列注释。 */
	public static String columnHash(String tableName, ColumnInfoBO column) {
		return sha256("C\u0000" + tableName + '\u0000' + column.getName() + '\u0000'
				+ Objects.toString(column.getType(), "") + '\u0000' + Objects.toString(column.getDescription(), ""));
	}

	static String sha256(String text) {
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * 一条注释的依据（spec 4.8）。每一类依据是否可用由程序判断，模型返回的依据文本只用于展示。
	 *
	 * @param name 名字切词后都看得懂
	 * @param sample 样本或格式能说明含义
	 * @param relation 外键、推断关联或主键
	 * @param knowledge 匹配到得分不低于 2 的业务知识，且模型引用了它
	 * @param contradiction 依据之间矛盾，或者模型写了"推测"
	 */
	public record Evidence(boolean name, boolean sample, boolean relation, boolean knowledge, boolean contradiction) {

		public int count() {
			return (name ? 1 : 0) + (sample ? 1 : 0) + (relation ? 1 : 0) + (knowledge ? 1 : 0);
		}

	}

	/** 高：至少两类依据且没有矛盾；中：一类；低：没有依据或有矛盾。 */
	public static String confidence(Evidence evidence) {
		if (evidence.contradiction() || evidence.count() == 0) {
			return LOW;
		}
		return evidence.count() >= 2 ? HIGH : MEDIUM;
	}

	/** 样本依据：格式本身能说明含义、疑似枚举，或者数值列和用途一致。 */
	static boolean sampleSupports(ColumnProfile profile, String role) {
		if (profile.format().strong() || profile.enumLike()) {
			return true;
		}
		return profile.format().numeric() && role != null
				&& List.of("MEASURE", "PRIMARY_KEY", "FOREIGN_KEY").contains(role);
	}

	/** 矛盾：用途和格式明显冲突，或者描述里写了"推测"。 */
	static boolean contradicts(ColumnProfile profile, String role, String description) {
		if (description != null && description.contains("推测")) {
			return true;
		}
		if (profile.sampledRows() == 0 || profile.format() == ColumnProfile.Format.EMPTY || role == null) {
			return false;
		}
		if ("MEASURE".equals(role)) {
			return profile.format().temporal() || profile.format() == ColumnProfile.Format.TEXT
					|| profile.format() == ColumnProfile.Format.PHONE || profile.format() == ColumnProfile.Format.EMAIL;
		}
		if ("TIME".equals(role)) {
			return !profile.format().temporal() && profile.format() != ColumnProfile.Format.INTEGER;
		}
		return false;
	}

	/** 置信度排序用的权重：低 3、中 2、高 1，空 0。 */
	public static int weight(String confidence) {
		if (LOW.equals(confidence)) {
			return 3;
		}
		if (MEDIUM.equals(confidence)) {
			return 2;
		}
		return HIGH.equals(confidence) ? 1 : 0;
	}

	public static int rank(String confidence) {
		if (HIGH.equals(confidence)) {
			return 3;
		}
		if (MEDIUM.equals(confidence)) {
			return 2;
		}
		return LOW.equals(confidence) ? 1 : 0;
	}

}
