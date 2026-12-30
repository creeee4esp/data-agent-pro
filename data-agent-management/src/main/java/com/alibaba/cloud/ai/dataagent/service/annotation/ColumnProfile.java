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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 一列的抽样画像（schema annotation spec 4.2）：样本值、去重数、空值率、格式特征、疑似枚举的取值分布、数值范围。
 *
 * @param sampledRows 抽样的行数
 * @param samples 去重后的样本值（最多 5 个，每个最长 50 字符）
 * @param distinct 抽样里的去重数
 * @param nullRate 抽样里的空值比例
 * @param format 格式特征
 * @param enumDistribution 疑似枚举时的取值分布（取值 → 占比），否则为空
 * @param min 数值列的最小值，否则为 null
 * @param max 数值列的最大值，否则为 null
 * @param values 抽样里出现过的全部非空取值（最多 200 个，跨表统一时比较重合度用）
 */
public record ColumnProfile(int sampledRows, List<String> samples, int distinct, double nullRate, Format format,
		Map<String, Double> enumDistribution, String min, String max, Set<String> values) {

	/** 格式特征 */
	public enum Format {

		EMPTY, INTEGER, DECIMAL, DATE, DATETIME, TIMESTAMP, PHONE, EMAIL, ID_CARD, URL, IP, JSON, UUID, CODE, TEXT;

		/** 格式本身就能说明含义（作为"样本"依据） */
		public boolean strong() {
			return switch (this) {
				case DATE, DATETIME, TIMESTAMP, PHONE, EMAIL, ID_CARD, URL, IP, JSON, UUID -> true;
				default -> false;
			};
		}

		public boolean numeric() {
			return this == INTEGER || this == DECIMAL;
		}

		public boolean temporal() {
			return this == DATE || this == DATETIME || this == TIMESTAMP;
		}

	}

	public static final ColumnProfile NONE = new ColumnProfile(0, List.of(), 0, 0, Format.EMPTY, Map.of(), null, null,
			Set.of());

	static final int MAX_SAMPLES = 5;

	static final int MAX_SAMPLE_LENGTH = 50;

	static final int MAX_ENUM_DISTINCT = 10;

	static final int MIN_ROWS_FOR_ENUM = 20;

	private static final int MAX_VALUES = 200;

	private static final Pattern INTEGER = Pattern.compile("-?\\d+");

	private static final Pattern DECIMAL = Pattern.compile("-?\\d+\\.\\d+");

	private static final Pattern DATE = Pattern.compile("\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}|\\d{8}");

	private static final Pattern DATETIME = Pattern
		.compile("\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}[ T]\\d{1,2}:\\d{2}(:\\d{2}(\\.\\d+)?)?");

	private static final Pattern PHONE = Pattern.compile("1[3-9]\\d{9}|1[3-9]\\d\\*{4}\\d{4}");

	private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[A-Za-z]{2,}");

	private static final Pattern ID_CARD = Pattern.compile("\\d{17}[\\dXx]|\\d{6}\\*{8}\\d{3}[\\dXx]");

	private static final Pattern URL = Pattern.compile("(?i)https?://\\S+");

	private static final Pattern IP = Pattern.compile("(\\d{1,3}\\.){3}\\d{1,3}");

	private static final Pattern UUID = Pattern
		.compile("[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}");

	private static final Pattern CODE = Pattern.compile("[A-Za-z0-9]+([-_][A-Za-z0-9]+)*");

	/** 根据抽样的取值计算画像（values 里 null 表示空值）。 */
	public static ColumnProfile of(List<String> rawValues) {
		int rows = rawValues.size();
		if (rows == 0) {
			return NONE;
		}
		List<String> nonNull = new ArrayList<>();
		for (String value : rawValues) {
			if (value != null && !value.isEmpty() && !"null".equalsIgnoreCase(value)) {
				nonNull.add(value);
			}
		}
		double nullRate = (double) (rows - nonNull.size()) / rows;
		if (nonNull.isEmpty()) {
			return new ColumnProfile(rows, List.of(), 0, nullRate, Format.EMPTY, Map.of(), null, null, Set.of());
		}
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (String value : nonNull) {
			counts.merge(value, 1, Integer::sum);
		}
		List<String> samples = new ArrayList<>();
		for (String value : counts.keySet()) {
			if (samples.size() >= MAX_SAMPLES) {
				break;
			}
			samples.add(value.length() <= MAX_SAMPLE_LENGTH ? value : value.substring(0, MAX_SAMPLE_LENGTH) + "…");
		}
		Format format = detect(nonNull);
		Map<String, Double> distribution = Map.of();
		if (counts.size() <= MAX_ENUM_DISTINCT && rows >= MIN_ROWS_FOR_ENUM && format != Format.TEXT
				&& !format.temporal()) {
			Map<String, Double> d = new LinkedHashMap<>();
			counts.entrySet()
				.stream()
				.sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
				.forEach(e -> d.put(e.getKey(), Math.round(1000.0 * e.getValue() / nonNull.size()) / 1000.0));
			distribution = Collections.unmodifiableMap(d);
		}
		String min = null;
		String max = null;
		if (format.numeric()) {
			BigDecimal lo = null;
			BigDecimal hi = null;
			for (String value : nonNull) {
				BigDecimal n = new BigDecimal(value);
				lo = lo == null || n.compareTo(lo) < 0 ? n : lo;
				hi = hi == null || n.compareTo(hi) > 0 ? n : hi;
			}
			min = lo.toPlainString();
			max = hi.toPlainString();
		}
		Set<String> values = new LinkedHashSet<>();
		for (String value : counts.keySet()) {
			if (values.size() >= MAX_VALUES) {
				break;
			}
			values.add(value);
		}
		return new ColumnProfile(rows, List.copyOf(samples), counts.size(), nullRate, format, distribution, min, max,
				Collections.unmodifiableSet(values));
	}

	/** 是否疑似枚举 */
	public boolean enumLike() {
		return !enumDistribution.isEmpty();
	}

	/** 两列取值的重合度：交集 / 较小的取值集合。任一方没有取值时为 0。 */
	public double overlap(ColumnProfile other) {
		if (values.isEmpty() || other.values.isEmpty()) {
			return 0;
		}
		Set<String> small = values.size() <= other.values.size() ? values : other.values;
		Set<String> large = small == values ? other.values : values;
		long hit = small.stream().filter(large::contains).count();
		return (double) hit / small.size();
	}

	/** 给模型看的一行画像 */
	public String describe() {
		return describe(true);
	}

	/** 给模型看的一行画像；{@code withValues} 为 false 时不带具体取值，只带统计 */
	public String describe(boolean withValues) {
		if (sampledRows == 0) {
			return "无样本";
		}
		StringBuilder text = new StringBuilder();
		text.append("抽样 ").append(sampledRows).append(" 行，去重 ").append(distinct);
		text.append("，空值 ").append(Math.round(nullRate * 100)).append("%");
		text.append("，格式 ").append(format.name());
		if (!withValues) {
			if (enumLike()) {
				text.append("，疑似枚举（").append(enumDistribution.size()).append(" 个取值）");
			}
			return text.toString();
		}
		if (min != null) {
			text.append("，范围 ").append(min).append(" ~ ").append(max);
		}
		if (enumLike()) {
			List<String> parts = new ArrayList<>();
			enumDistribution.forEach((k, v) -> parts.add(k + ":" + Math.round(v * 100) + "%"));
			text.append("，疑似枚举 {").append(String.join(", ", parts)).append("}");
		}
		else if (!samples.isEmpty()) {
			text.append("，样本 ").append(String.join(" | ", samples));
		}
		return text.toString();
	}

	static Format detect(List<String> values) {
		for (Format candidate : List.of(Format.UUID, Format.ID_CARD, Format.PHONE, Format.EMAIL, Format.URL, Format.IP,
				Format.DATETIME, Format.DATE, Format.TIMESTAMP, Format.INTEGER, Format.DECIMAL, Format.JSON,
				Format.CODE)) {
			if (values.stream().allMatch(v -> matches(candidate, v.strip()))) {
				return candidate;
			}
		}
		// 整数和小数混合
		if (values.stream()
			.allMatch(v -> INTEGER.matcher(v.strip()).matches() || DECIMAL.matcher(v.strip()).matches())) {
			return Format.DECIMAL;
		}
		return Format.TEXT;
	}

	private static boolean matches(Format format, String v) {
		return switch (format) {
			case UUID -> UUID.matcher(v).matches() && v.length() >= 32;
			case ID_CARD -> ID_CARD.matcher(v).matches();
			case PHONE -> PHONE.matcher(v).matches();
			case EMAIL -> EMAIL.matcher(v).matches();
			case URL -> URL.matcher(v).matches();
			case IP -> IP.matcher(v).matches();
			case DATETIME -> DATETIME.matcher(v).matches();
			case DATE -> DATE.matcher(v).matches() && plausibleDate(v);
			case TIMESTAMP ->
				(v.length() == 10 || v.length() == 13) && INTEGER.matcher(v).matches() && plausibleTimestamp(v);
			case INTEGER -> INTEGER.matcher(v).matches();
			case DECIMAL -> DECIMAL.matcher(v).matches();
			case JSON -> (v.startsWith("{") && v.endsWith("}")) || (v.startsWith("[") && v.endsWith("]"));
			case CODE -> CODE.matcher(v).matches() && v.chars().anyMatch(Character::isLetter)
					&& v.chars().anyMatch(Character::isDigit) && v.length() <= 32;
			default -> false;
		};
	}

	private static boolean plausibleDate(String v) {
		String digits = v.replaceAll("[-/]", "");
		if (digits.length() != 8) {
			// 2026-1-5 这类不补零的日期
			return true;
		}
		int year = Integer.parseInt(digits.substring(0, 4));
		int month = Integer.parseInt(digits.substring(4, 6));
		int day = Integer.parseInt(digits.substring(6, 8));
		return year >= 1900 && year <= 2100 && month >= 1 && month <= 12 && day >= 1 && day <= 31;
	}

	/** 10 位秒或 13 位毫秒，对应 2000 ~ 2100 年 */
	private static boolean plausibleTimestamp(String v) {
		long n = Long.parseLong(v);
		long seconds = v.length() == 13 ? n / 1000 : n;
		return seconds >= 946_684_800L && seconds <= 4_102_444_800L;
	}

}
