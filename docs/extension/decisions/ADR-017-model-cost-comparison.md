# ADR-017 模型成本与效果配对评测

> 2026-12-14 更新。当前路径及旧入口兼容说明见[本地数据与评测入口](../guides/local-data-and-benchmarks.md)。以下保留决策当时的用法。

## 决策

P4 只在测试源码中装配。复用 BenchmarkEnvironment、QuestionLoader、EndToEndBenchmarkIT.runQuestion、ResultComparator、RecallMetrics 和 BenchmarkReportWriter。唯一涉及生产观测的增量是为 SHADOW 暴露供应商已返回的 cached_input_tokens 子集，原生计量、模型请求和默认配置不变。

线上算法和模型比较分开。固定 legacy、simple、默认工具、无 JOIN 扩展、无额外证据召回、温度 0、maxTokens 16000。全题集按原顺序执行，重复 ID、混合变因和不完整配对均拒绝。Chat 轴固定第一款 Embedding 并共用内存索引。Embedding 轴固定第一款 Chat，按相同数据库快照与初始化方法各自重建向量。两个轴分别运行基准组合，不能将一个轴的基准延迟直接拿给另一个轴。

实验前和每个候选结束后核对 MySQL 表结构与 CHECKSUM TABLE EXTENDED 汇总指纹。校验需要非生产、只读、实验期间不变的快照，不能代替隔离快照。记录配置、题集、模板、工具定义、核心代码、端点摘要、模型和价格，实验 ID 各自唯一。固定模板不保证召回内容或实际问题上下文完全相同。

## 入口和授权

在仓库根目录使用 Windows Maven Wrapper。以下命令只生成计划，不向模型或数据库发请求。

```powershell
.\mvnw.cmd -o -pl data-agent-management "-Dspotless.skip=true" "-Dtest=P4BenchmarkIT" test
```

默认读取模块下的 src/test/resources/p4-models.json，可用 benchmark.p4.plan 指定其他非秘密 JSON 文件。题集通过 benchmark.questions 配置。默认 m0.jsonl，使用全量题目。用 ModelComparisonTest 和 benchmark.p4.mockReport=true 生成合成样例。PLAN、MOCK、LIVE 均写到模块 target/p4 下不同目录，不能把 MOCK 数字作为模型表现引用。

真实执行前须经用户明确授权，确认脱敏的非生产数据、专用模型、价格、预算和供应商硬限额。默认不进入 LIVE。需显式指定 benchmark.p4.live=true 并将本次 PLAN 的 configHash 作为 BENCHMARK_P4_APPROVED_CONFIG。此项只绑定配置，不能代替费用限额。使用本机默认 JDBC 地址、enterprise_dw 系列测试库、benchmark.db.user 指定的 benchmark_ro 开头专用只读账号以及 BENCHMARK_DB_PASSWORD。前缀不保证权限，须提前核实数据库授权。不得复用应用数据库或生产凭据。

chat 与 embedding 是独立数组，每个条目使用以下字段。至少一轴有两个候选，另一轴至少有一个。配置内容须来自已确认的测试环境。

- provider 与 id 表示供应商和实际模型 ID。baseUrl 只允许无用户信息和查询参数的 HTTPS 或本机 HTTP 根地址，使用标准 OpenAI 兼容路径。
- keyEnv 仅填写 BENCHMARK_ 开头、_API_KEY 结尾的专用环境变量名。本地免认证可用 null。配置、缓存键和报告均不放凭据。
- currency 是整个计划的币种。price 为 null 表示无可靠价格。正式价格由人工按官方文档核对，不能从示例推导。对象字段为 version、effective（UTC ISO-8601）、source（公开官方 HTTPS 链接）、input、output、cachedInput、embedding。金额为每百万 Token 的十进制价格。仅在确认无差别定价时将 cachedInput 留空。分段、地域、多模态等不能可靠套用的价格请将 price 设为 null。

## 计量与限制

- Benchmark 的流式包装内部执行同步 Chat，测量完整模型请求，不测首 Token 时间。独立的 SDK 只安装本地 SpanProcessor。串行逐题 drain，初始化单列。模型次数为外层 Chat 未命中加 Embedding 首次尝试，Chat 轮次按请求去重试，HTTP 数包含重试。用同步 Spring Retry 上下文区分重试。工具只计 P3 的 executed。改并发、原生流或重试实现时需重新核实。
- Chat 客户端缓存 v2 使用供应商、无凭据端点、路径、模型、采样、消息、工具定义等字段。旧缓存不覆盖也不跨版本读取。历史报告兼容字段存等效量。replayed_usage 单列回放量和耗时。LIVE 绕开 Chat 和 Embedding 跨题缓存，保留 Embedding 单批内原有去重。价格折扣只使用供应商报告的缓存输入。
- 输入减缓存后计普通价，缓存子集计折扣价，输出及 Embedding 输入分别计价。缺少必要字段、响应模型与价格模型不同、价格缺失或未生效时费用未知，不将可见小计当作完整费用。没有请求时本轮消费为零。估算不等于实际账单。
- 单题任务时间从召回开始到候选 SQL 执行结束，排除参考答案与判分。请求时间来自 P1 Span。P50、P95 用最近秩。成功任务均费只含执行完成的任务，含答错。每正确 EX 成本用全部在线费用除以正确数，正确数为零时不可用。索引费用和延迟独立展示。
- EX 使用原有宽松匹配，Strict 与 Approx 同步保留。召回按每题多个可接受表集合取最佳，K 超过实际返回数量时不会补齐。失败阶段沿用原有归因并单列安全拒绝。SQL 失败率按最终执行失败题数除以全部题数。执行失败与答错互斥，API 失败按 HTTP 尝试数统计，Usage 缺失率含部分缺失。所有参考均不可用时停止比较。
- 排名仅比较同轴候选，不做跨币种换算。报告费用和正确率的绝对变化，不推断显著性。费用未知时不发布完整的价格与性价比排名。
