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

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 名字预处理（schema annotation spec 4.1）：切词、缩写展开、表名约定。结果只作为提示交给模型。
 */
public final class NameTokens {

	private static final Map<String, String> ABBREVIATIONS = load();

	/** 数仓分层前缀 */
	private static final Map<String, String> LAYER_PREFIXES = orderedMap("ods", "贴源层", "dwd", "明细层", "dwm", "中间层",
			"dws", "汇总层", "ads", "应用层", "dim", "维度表", "tmp", "临时表");

	/** 周期后缀 */
	private static final Map<String, String> PERIOD_SUFFIXES = orderedMap("di", "每日增量", "df", "每日全量", "1d", "近 1 天",
			"7d", "近 7 天", "30d", "近 30 天", "1m", "近 1 个月", "1w", "近 1 周", "his", "历史表", "hi", "小时增量");

	/** 驼峰、字母和数字的边界 */
	private static final Pattern BOUNDARY = Pattern
		.compile("(?<=[a-z])(?=[A-Z])|(?<=[A-Za-z])(?=\\d)|(?<=\\d)(?=[A-Za-z])");

	private NameTokens() {
	}

	/** 按下划线、连字符、驼峰、数字边界切开，转小写；纯数字的片段保留。 */
	public static List<String> split(String name) {
		if (name == null || name.isBlank()) {
			return List.of();
		}
		List<String> tokens = new ArrayList<>();
		for (String part : name.split("[_\\-\\s.$]+")) {
			for (String token : BOUNDARY.split(part)) {
				if (!token.isEmpty()) {
					tokens.add(token.toLowerCase(Locale.ROOT));
				}
			}
		}
		return tokens;
	}

	/** 缩写词典里的含义；没有时为 null。 */
	public static String meaning(String token) {
		return ABBREVIATIONS.get(token.toLowerCase(Locale.ROOT));
	}

	/**
	 * 片段是否"看得懂"：在缩写词典里，或者看起来是一个完整的英文单词（至少 3 个字母，含元音）。纯数字不算。
	 */
	public static boolean isKnown(String token) {
		if (meaning(token) != null) {
			return true;
		}
		return token.length() >= 3 && token.chars().allMatch(Character::isLetter)
				&& token.chars().anyMatch(c -> "aeiou".indexOf(c) >= 0);
	}

	/** 名字切词后每个字母片段都看得懂（数字片段忽略），且至少有一个字母片段。 */
	public static boolean readable(String name) {
		List<String> letters = split(name).stream().filter(t -> !t.chars().allMatch(Character::isDigit)).toList();
		return !letters.isEmpty() && letters.stream().allMatch(NameTokens::isKnown);
	}

	/** 给模型看的一行提示，例如 {@code pay_amt → pay / amt（金额）}。 */
	public static String hint(String name) {
		List<String> parts = new ArrayList<>();
		for (String token : split(name)) {
			String meaning = meaning(token);
			parts.add(meaning == null ? token : token + "（" + meaning + "）");
		}
		return String.join(" / ", parts);
	}

	/** 表名按下划线切开（不按数字边界切：1d、7d 这类后缀要保持完整），转小写 */
	private static List<String> tableParts(String tableName) {
		List<String> parts = new ArrayList<>();
		for (String part : tableName.toLowerCase(Locale.ROOT).split("[_\\-\\s.$]+")) {
			if (!part.isEmpty()) {
				parts.add(part);
			}
		}
		return parts;
	}

	/** 表名约定：分层前缀和周期后缀的含义；没有时为空列表。 */
	public static List<String> tableConventions(String tableName) {
		List<String> tokens = tableName == null ? List.of() : tableParts(tableName);
		if (tokens.isEmpty()) {
			return List.of();
		}
		List<String> result = new ArrayList<>();
		String prefix = LAYER_PREFIXES.get(tokens.get(0));
		if (prefix != null) {
			result.add(tokens.get(0) + "_ 前缀：" + prefix);
		}
		if (tokens.size() > 1) {
			String last = tokens.get(tokens.size() - 1);
			String lastTwo = tokens.size() > 2 ? tokens.get(tokens.size() - 2) + last : null;
			String suffix = PERIOD_SUFFIXES.get(last);
			if (suffix == null && lastTwo != null && PERIOD_SUFFIXES.containsKey(lastTwo)) {
				suffix = PERIOD_SUFFIXES.get(lastTwo);
				last = lastTwo;
			}
			if (suffix != null) {
				result.add("_" + last + " 后缀：" + suffix);
			}
		}
		return result;
	}

	/** 去掉分层前缀和周期后缀后的表名片段，用于判断表名本身是否看得懂。 */
	public static List<String> tableCoreTokens(String tableName) {
		List<String> tokens = new ArrayList<>(tableName == null ? List.of() : tableParts(tableName));
		if (!tokens.isEmpty() && LAYER_PREFIXES.containsKey(tokens.get(0))) {
			tokens.remove(0);
		}
		if (!tokens.isEmpty() && PERIOD_SUFFIXES.containsKey(tokens.get(tokens.size() - 1))) {
			tokens.remove(tokens.size() - 1);
		}
		List<String> result = new ArrayList<>();
		for (String token : tokens) {
			result.addAll(split(token));
		}
		return result;
	}

	private static Map<String, String> orderedMap(String... pairs) {
		Map<String, String> map = new LinkedHashMap<>();
		for (int i = 0; i + 1 < pairs.length; i += 2) {
			map.put(pairs[i], pairs[i + 1]);
		}
		return Collections.unmodifiableMap(map);
	}

	private static Map<String, String> load() {
		Map<String, String> map = new LinkedHashMap<>();
		try (InputStream in = NameTokens.class.getResourceAsStream("/annotation/abbreviations.txt")) {
			if (in == null) {
				return Map.of();
			}
			BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
			String line;
			while ((line = reader.readLine()) != null) {
				line = line.strip();
				int eq = line.indexOf('=');
				if (line.isEmpty() || line.startsWith("#") || eq <= 0) {
					continue;
				}
				map.put(line.substring(0, eq).strip().toLowerCase(Locale.ROOT), line.substring(eq + 1).strip());
			}
		}
		catch (IOException e) {
			throw new UncheckedIOException(e);
		}
		return Collections.unmodifiableMap(map);
	}

}
