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
package com.alibaba.cloud.ai.dataagent.benchmark;

import com.alibaba.cloud.ai.dataagent.properties.LocalDataPaths;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import com.alibaba.cloud.ai.dataagent.benchmark.ModelComparison.Arm;
import com.alibaba.cloud.ai.dataagent.benchmark.ModelComparison.Manifest;
import com.alibaba.cloud.ai.dataagent.benchmark.ModelComparison.Model;
import com.alibaba.cloud.ai.dataagent.benchmark.ModelComparison.Price;
import com.alibaba.cloud.ai.dataagent.benchmark.ModelComparison.Setup;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.llm.impls.StreamLlmService;
import com.alibaba.cloud.ai.dataagent.service.nl2sql.Nl2SqlServiceImpl;
import com.alibaba.cloud.ai.dataagent.util.JsonParseUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** 显式运行，默认只做计划。真实运行另需非生产快照、专用凭证和预算确认。 */
class ModelComparisonBenchmarkIT {

	static final Path OUTPUT = LocalDataPaths.root().resolve("benchmark-results/model-comparison");

	private static final ObjectMapper JSON = new ObjectMapper();

	record Profile(String provider, String id, String baseUrl, String keyEnv, Price price) {

		Profile {
			// 此专用凭据不得交给配置文件指定的任意主机或其他提供商。
			boolean deepSeek = "deepseek".equals(provider);
			if (deepSeek != BenchmarkConfig.DEEPSEEK_KEY.equals(keyEnv) || deepSeek
					&& (!BenchmarkConfig.DEEPSEEK_URL.equals(baseUrl) || !BenchmarkConfig.DEEPSEEK_MODEL.equals(id))) {
				throw new IllegalArgumentException("Invalid DeepSeek benchmark profile");
			}
		}

		Model descriptor() throws Exception {
			URI endpoint = URI.create(baseUrl);
			if (endpoint.getHost() == null || endpoint.getUserInfo() != null || endpoint.getQuery() != null
					|| endpoint.getFragment() != null || !endpoint.getPath().matches("(/[a-zA-Z0-9._-]+)*/?")
					|| !("https".equals(endpoint.getScheme()) || "http".equals(endpoint.getScheme())
							&& List.of("127.0.0.1", "localhost").contains(endpoint.getHost()))
					|| !provider.matches("[A-Za-z0-9._-]+") || !id.matches("[A-Za-z0-9._:/-]+")
					|| (keyEnv != null && !BenchmarkConfig.DEEPSEEK_KEY.equals(keyEnv)
							&& !keyEnv.matches("BENCHMARK_[A-Z0-9_]+_API_KEY"))) {
				throw new IllegalArgumentException("Invalid benchmark model configuration");
			}
			if (price != null && price.source() != null
					&& !price.source().matches("https://[a-zA-Z0-9.-]+/[a-zA-Z0-9./_#-]*")) {
				throw new IllegalArgumentException("Use a public pricing URL without credentials or query");
			}
			return new Model(provider, id, hash(baseUrl.getBytes(StandardCharsets.UTF_8)), price);
		}

		BenchmarkConfig chatConfig(BenchmarkConfig base, Map<String, String> env) {
			if ("deepseek".equals(provider)) {
				return base.withDeepSeek(env);
			}
			return base.toBuilder()
				.chatProvider("custom")
				.chatBaseUrl(baseUrl)
				.chatModel(id)
				.chatCompletionsPath("")
				.chatApiKey(key(env))
				.build();
		}

		String key(Map<String, String> env) {
			if (keyEnv == null) {
				return "";
			}
			String value = env.get(keyEnv);
			if (value == null || value.isBlank()) {
				throw new IllegalStateException("Missing benchmark credentials");
			}
			return value;
		}
	}

	record Plan(String currency, List<Profile> chat, List<Profile> embedding) {

		Plan {
			if (embedding.stream().anyMatch(p -> "deepseek".equals(p.provider))) {
				throw new IllegalArgumentException("DeepSeek profile is chat-only");
			}
		}
	}

	static String hash(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}

	private static String prompts() throws Exception {
		Path root = Path.of("src/main/resources/prompts");
		var files = new TreeMap<String, String>();
		try (var paths = Files.walk(root)) {
			for (Path p : paths.filter(Files::isRegularFile).toList()) {
				files.put(root.relativize(p).toString().replace('\\', '/'), hash(Files.readAllBytes(p)));
			}
		}
		return hash(JSON.writeValueAsBytes(files));
	}

	private static String snapshot(BenchmarkConfig config) throws Exception {
		var checks = new TreeMap<String, String>();
		try (var connection = DriverManager.getConnection(config.getJdbcUrl(), config.getDbUser(),
				config.getDbPassword()); var statement = connection.createStatement()) {
			for (String name : BenchmarkEnvironment.listTables(config)) {
				String table = "`" + name.replace("`", "``") + "`";
				String ddl;
				try (var rs = statement.executeQuery("SHOW CREATE TABLE " + table)) {
					rs.next();
					ddl = rs.getString(2);
				}
				try (var rs = statement.executeQuery("CHECKSUM TABLE " + table + " EXTENDED")) {
					if (!rs.next() || rs.getString(2) == null) {
						throw new IllegalStateException("Snapshot checksum unavailable");
					}
					checks.put(name, hash((ddl + "\n" + rs.getString(2)).getBytes(StandardCharsets.UTF_8)));
				}
			}
		}
		return hash(JSON.writeValueAsBytes(checks));
	}

	@Test
	void compare() throws Exception {
		var base = BenchmarkConfig.from(System.getProperties(), System.getenv());
		if (!base.getLinker().equals("legacy") || !base.getVectorStore().equals("simple")
				|| Boolean.getBoolean("benchmark.hybrid") || Boolean.getBoolean("benchmark.join-graph")
				|| Boolean.getBoolean("benchmark.evidence-recall") || base.isChatCacheOnly()
				|| !base.getCompletionTools().isEmpty() || !base.getChatCompletionsPath().isEmpty()) {
			throw new IllegalArgumentException(
					"Model comparison freezes legacy/simple and default tool, path and retrieval settings");
		}
		Path file = Path.of(BenchmarkConfig.option(System.getProperties(), "benchmark.model-comparison.plan",
				"benchmark.p4.plan", "src/test/resources/model-comparison.json"));
		byte[] planBytes = Files.readAllBytes(file);
		var plan = JSON.readValue(planBytes, Plan.class);
		boolean live = Boolean.parseBoolean(BenchmarkConfig.option(System.getProperties(),
				"benchmark.model-comparison.live", "benchmark.p4.live", "false"));
		String data = hash(Files.readAllBytes(base.getQuestionsFile()));
		var questions = QuestionLoader.load(base.getQuestionsFile());
		var ids = questions.stream().map(BenchmarkQuestion::getId).toList();
		if (ids.isEmpty() || ids.stream().distinct().count() != ids.size() || !plan.currency.matches("[A-Z]{3}")) {
			throw new IllegalArgumentException("Invalid question IDs or currency");
		}
		if (!data.equals(hash(Files.readAllBytes(base.getQuestionsFile())))) {
			throw new IllegalStateException("Dataset changed while loading");
		}
		String prompt = prompts();
		String tools = hash(Files.readAllBytes(
				Path.of("src/main/java/com/alibaba/cloud/ai/dataagent/service/schemalink/SchemaCompletionTools.java")));
		var settings = new TreeMap<String, Object>();
		settings.put("schema", base.getSchemaName());
		settings.put("strategy", "legacy/simple; join=false; evidence=false; hybrid=false; cold client cache");
		settings.put("chat", "OpenAI compatible, temperature=0, maxTokens=16000, /v1/chat/completions");
		if (plan.chat.stream().anyMatch(p -> "deepseek".equals(p.provider))) {
			settings.put("deepseek", "Chat override: " + BenchmarkConfig.DEEPSEEK_PATH + ", thinking=disabled");
		}
		settings.put("embedding", "/v1/embeddings; per-model initialization");
		settings.put("maxSqlFixes", EndToEndBenchmarkIT.MAX_FIX);
		settings.put("comparator", hash(Files
			.readAllBytes(Path.of("src/test/java/com/alibaba/cloud/ai/dataagent/benchmark/ResultComparator.java"))));
		settings.put("ks", base.getKs());
		settings.put("dataset", data);
		settings.put("prompts", prompt);
		settings.put("tools", tools);
		var vector = new DataAgentProperties().getVectorStore();
		settings.put("tableTopK", vector.getTableTopkLimit());
		settings.put("tableThreshold", vector.getTableSimilarityThreshold());
		settings.put("modelPlan", hash(planBytes));
		var code = new TreeMap<String, String>();
		for (var path : List.of("main/java/com/alibaba/cloud/ai/dataagent/prompt/PromptHelper",
				"main/java/com/alibaba/cloud/ai/dataagent/service/nl2sql/Nl2SqlServiceImpl",
				"main/java/com/alibaba/cloud/ai/dataagent/service/aimodelconfig/DynamicModelFactory",
				"main/java/com/alibaba/cloud/ai/dataagent/service/aimodelconfig/UsageObservedOpenAiApi",
				"test/java/com/alibaba/cloud/ai/dataagent/benchmark/EndToEndBenchmarkIT",
				"test/java/com/alibaba/cloud/ai/dataagent/benchmark/ModelComparisonBenchmarkIT",
				"test/java/com/alibaba/cloud/ai/dataagent/benchmark/BenchmarkEnvironment",
				"test/java/com/alibaba/cloud/ai/dataagent/benchmark/BenchmarkUsageMeter",
				"test/java/com/alibaba/cloud/ai/dataagent/benchmark/ModelComparison")) {
			code.put(path, hash(Files.readAllBytes(Path.of("src", path + ".java"))));
		}
		settings.put("code", code);
		String config = hash(JSON.writeValueAsBytes(settings));
		List<Model> chats = new ArrayList<>();
		List<Model> embeddings = new ArrayList<>();
		for (var p : plan.chat) {
			chats.add(p.descriptor());
		}
		for (var p : plan.embedding) {
			embeddings.add(p.descriptor());
		}
		if (!live) {
			Path dir = Files.createDirectories(OUTPUT.resolve("PLAN-" + UUID.randomUUID()));
			var report = Map.of("mode", "PLAN", "settings", settings, "configHash", config, "questions", ids, "chat",
					chats, "embedding", embeddings, "currency", plan.currency, "created", Instant.now(),
					"maxChatOutputPerArmWithRetries", 6L * 10 * 16000 * ids.size());
			BenchmarkReportWriter.writeFiles(dir, report,
					"# Model comparison PLAN\n\n仅生成计划，未连接模型和数据库。\n\n"
							+ "- Chat 对照固定首个 Embedding，Embedding 对照固定首个 Chat。每组至少两个候选。\n" + "- 题数 " + ids.size()
							+ "，Chat 候选 " + chats.size() + "，Embedding 候选 " + embeddings.size() + "。题集 SHA-256 " + data
							+ "，配置 SHA-256 " + config + "\n- 每个候选的 Chat 输出条件上限 " + (6L * 10 * 16000 * ids.size())
							+ " Token，按每题至多 6 个逻辑请求、每次至多 10 次尝试计算。输入、索引和金额上限未知。\n"
							+ "- 真实运行前需确认隔离数据库和只读账号、模型及价格版本、供应商硬限额与预算授权。\n");
			return;
		}
		if (!config.equals(BenchmarkConfig.option(System.getenv(), "BENCHMARK_MODEL_COMPARISON_APPROVED_CONFIG",
				"BENCHMARK_P4_APPROVED_CONFIG", null))
				|| !base.getSchemaName().matches("enterprise_dw(_[a-zA-Z0-9]+)?")
				|| !base.getJdbcUrl()
					.equals(BenchmarkConfig.from(Map.of("benchmark.schema", base.getSchemaName()), Map.of())
						.getJdbcUrl())
				|| !base.getDbUser().matches("benchmark_ro[_a-zA-Z0-9]*")
				|| System.getenv().getOrDefault("BENCHMARK_DB_PASSWORD", "").isBlank() || chats.isEmpty()
				|| embeddings.isEmpty() || chats.size() + embeddings.size() < 3) {
			throw new IllegalStateException("No approved non-production comparison plan");
		}
		plan.chat.forEach(p -> p.key(System.getenv()));
		plan.embedding.forEach(p -> p.key(System.getenv()));
		String snapshot = snapshot(base);
		List<Manifest> experiments = new ArrayList<>();
		if (chats.size() > 1) {
			experiments.add(new Manifest("chat", "LIVE", plan.currency, data, config, snapshot, prompt, tools,
					base.getKs(), ids, chats.stream().map(c -> new Arm(c, embeddings.get(0))).toList(), Instant.now()));
		}
		if (embeddings.size() > 1) {
			experiments.add(new Manifest("embedding", "LIVE", plan.currency, data, config, snapshot, prompt, tools,
					base.getKs(), ids, embeddings.stream().map(e -> new Arm(chats.get(0), e)).toList(), Instant.now()));
		}
		for (var manifest : experiments) {
			var comparison = new ModelComparison(manifest);
			var indexing = new LinkedHashMap<String, Setup>();
			boolean varyChat = manifest.axis().equals("chat");
			for (int i = 0; i < (varyChat ? 1 : embeddings.size()); i++) {
				var meter = new BenchmarkUsageMeter();
				var embedding = plan.embedding.get(i);
				var configBase = base.toBuilder()
					.embeddingModel(embedding.id)
					.embeddingBaseUrl(embedding.baseUrl)
					.chatModel("")
					.chatApiKey("")
					.build();
				try (var env = BenchmarkEnvironment.initialize(configBase, meter, embedding.key(System.getenv()))) {
					var init = meter.drain();
					if (init.attempts().isEmpty()) {
						throw new IllegalStateException("No embedding telemetry during index initialization");
					}
					indexing.put("index-" + i,
							new Setup(
									ModelComparison.usage(init.attempts(), manifest.arms().get(i), manifest.started()),
									init.attempts(), env.getInitMillis(), env.getTableCount()));
					for (int j = 0; j < (varyChat ? chats.size() : 1); j++) {
						var chat = plan.chat.get(j);
						env.selectComparisonChat(chat.chatConfig(configBase, System.getenv()));
						var arm = manifest.arms().get(varyChat ? j : i);
						comparison.add(arm, run(manifest, arm, questions, env, meter));
						if (!snapshot.equals(snapshot(base))) {
							throw new IllegalStateException("Database changed during comparison");
						}
					}
				}
				finally {
					meter.shutdownMeter();
				}
			}
			comparison.write(OUTPUT, indexing, settings);
		}
	}

	static List<ModelComparison.Row> run(Manifest manifest, Arm arm, List<BenchmarkQuestion> questions,
			BenchmarkEnvironment env, BenchmarkUsageMeter meter) {
		var linker = SchemaLinkerRegistry.create("legacy", env);
		var llm = new StreamLlmService(env.getAiModelRegistry());
		var nl2Sql = new Nl2SqlServiceImpl(llm, new JsonParseUtil(llm));
		var db = env.getDatabaseUtil().getAgentDbConfig(null);
		var accessor = env.getDatabaseUtil().getAgentAccessor(null);
		List<ModelComparison.Row> rows = new ArrayList<>();
		for (var question : questions) {
			var result = EndToEndBenchmarkIT.runQuestion(question, linker, env, nl2Sql, db, accessor, null, null);
			var batch = meter.drain();
			var cache = env.getChatModel().drainCacheStats();
			if (cache.hits() != 0 || cache
				.misses() != batch.attempts().stream().filter(a -> "chat".equals(a.type()) && a.retry() == 0).count()) {
				throw new IllegalStateException("Inconsistent live measurement, refusing to rank");
			}
			rows.add(ModelComparison.row(manifest, arm, question, result, batch, cache));
		}
		return rows;
	}

}
