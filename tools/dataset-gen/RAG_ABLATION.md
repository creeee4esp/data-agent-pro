# 用四组配对实验评估 RAG

同一批题各跑四次，只改变两个开关。分析脚本仅用 Python 3.9+ 标准库，准备输入和分析报告均离线运行。生成报告的 Java 集成测试需要数据库、向量模型和对话模型，调用收费接口会产生费用。

| 组 | 题集提示 | 知识检索 | 目的 |
| --- | --- | --- | --- |
| A | 关 | 关 | 无业务提示的基线 |
| B | 开 | 关 | 测量人工口径带来的变化 |
| C | 关 | 开 | 模拟用户只提交问题 |
| D | 开 | 开 | 测量已有口径时检索的增量 |

优先看 **C − A**。再看 D − B，判断已有提示时能否继续受益。B − A 和 D − C 衡量提示的影响。D − A 同时改变了两个条件，不能用来估计检索的独立收益。这里切换的是业务知识检索，四组保留相同的表和列召回流程。

## 准备输入

从仓库根目录运行。示例使用 PowerShell。

```powershell
$tool = "tools/dataset-gen/rag_ablation.py"
$qs = @("tools/dataset-gen/questions/s2.jsonl", "tools/dataset-gen/questions/s3.jsonl")
$dir = "tools/dataset-gen/out/rag-run"
python $tool prepare --questions @qs --out $dir
```

`original.jsonl` 保留原题，`masked.jsonl` 仅将 `evidence` 置空。`plan.json` 包含 A 到 D 的文件名、开关及带题集摘要的标签。再次运行请换新目录。分析时始终使用未改动的原题，避免把无提示组的所有样本都归为“原题无提示”。

## 生成报告

已经有四份报告可以跳过这一步。使用 [数据集生成说明](README.md) 准备独立的 `enterprise_dw_l` 测试库，与[知识库语料](knowledge/README.md)的表范围保持一致。生成器可能重建库，请勿连接生产环境。评测时只给账号测试库的只读权限。

以下示例使用仓库原有的 `EndToEndBenchmarkIT`。预先配置环境变量 `BENCHMARK_DB_PASSWORD`、`BENCHMARK_CHAT_API_KEY`、`BENCHMARK_CHAT_MODEL`、`BENCHMARK_CHAT_BASE_URL` 和 `BENCHMARK_DB_USER`。向量模型默认使用本机 `http://localhost:11434` 上的 `qwen3-embedding:0.6b`。先用少量题确认服务和费用。切换模型版本、语料或采样参数时换新目录，组间共用缓存。

```powershell
$plan = Get-Content -Raw "$dir/plan.json" | ConvertFrom-Json
$root = (Resolve-Path $dir).Path
foreach ($p in $plan) {
    $file = Join-Path $root $p.questions
    $opts = @(
        "-Dtest=EndToEndBenchmarkIT", "-Djacoco.skip=true",
        "-Dbenchmark.schema=enterprise_dw_l", "-Dbenchmark.linker=agentic",
        "-Dbenchmark.db.user=$env:BENCHMARK_DB_USER",
        "-Dbenchmark.chat.model=$env:BENCHMARK_CHAT_MODEL",
        "-Dbenchmark.chat.base-url=$env:BENCHMARK_CHAT_BASE_URL",
        "-Dbenchmark.chat.cache-dir=$root/chat", "-Dbenchmark.embedding.cache-dir=$root/vectors",
        "-Dbenchmark.report-dir=$root/schema-benchmark",
        "-Dbenchmark.questions=$file", "-Dbenchmark.label=$($p.label)",
        "-Dbenchmark.evidence-recall=$($p.evidenceRecall)"
    )
    .\mvnw.cmd -pl data-agent-management test @opts
    if ($LASTEXITCODE -ne 0) { throw "组 $($p.arm) 运行失败" }
    $reports = @(Get-ChildItem "$root/e2e-benchmark/*-$($p.label)/report.json")
    if ($reports.Count -ne 1) { throw "组 $($p.arm) 报告数量异常" }
    Copy-Item -LiteralPath $reports[0].FullName -Destination "$root/$($p.arm).json"
}
```

若评测器已支持 `benchmark.question-evidence`，四组都把 `$file` 指向 `original.jsonl`，并向 `$opts` 添加 `"-Dbenchmark.question-evidence=$($p.questionEvidence)"`。这种版本直接验证 `run.questionEvidence` 与逐题证据来源。旧版缺少这个开关，脚本核验 `prepare` 的标签。标签只能帮助排查文件错配，不能证明实际发送的提示正确。建议同时核对调用日志。

## 生成配对分析与案例

```powershell
python $tool report --questions @qs --reports "$dir/A.json" "$dir/B.json" "$dir/C.json" "$dir/D.json" --out "$dir/analysis"
```

- `summary.md` 对照宽松 EX、严格 EX、近似 EX，按题集、原题提示、难度和标签拆分宽松 EX。
- `summary.json` 保存四个方向的翻转数、净变化、失败阶段分布、原题无提示时的 EX 差异、C 与 D 检索文本差异和异常题号。`flipStages` 将改善题按原组失败阶段归类，将退化题按新组失败阶段归类。
- `bad-cases.jsonl` 每行对应至少一组严格匹配失败的题。`transitions.AC` 从 A 看 C，`gain` 表示改对，`loss` 表示退化，`bothWrong` 表示都错，`bothRight` 表示均通过宽松 EX。`arms` 提供阶段、选表命中和可核查信号。加 `--include-text` 才会写入原问题、提示、SQL、检索文本、异常等内容。原始报告、缓存和详细案例可能含敏感信息，请保留在本机。

分析以题号配对，拒绝缺题、重复题号、指标类型错误以及四组数据源、表数、模型、召回策略或外键补全设置不一致。旧报告没有记录的向量模型、语料版本或采样参数，需要运行者另外确认。异常保留在主结果的分母内，另给出排除异常题的对照。无提示题中 A 与 B、C 与 D 应收到等价输入，分数有差异时先排查随机性、缓存和服务异常。

## 阅读结果

主指标沿用 `ResultComparator` 的宽松执行匹配，允许额外列及列顺序变化。严格匹配要求列数和列序一致。近似匹配进一步放宽数值误差并忽略行序。单一数据库快照上执行结果匹配不能保证 SQL 在其他数据上等价。

净变化为 `100 × (改善题数 − 退化题数) / 总题数`，单位是百分点。主指标按题有放回重采样 20,000 次，固定种子 20261229，报告 2.5% 和 97.5% 分位数。所有题的变化完全相同时不展示区间，不能据此断言两种配置等价。精确双侧 McNemar 检验只看发生翻转的题，报告未校正多重比较。预先确定主要对照，其余小分组用于定位问题。相似题之间可能相关，谨慎外推。

优先查看 `loss`，再看 `bothWrong`。区分未拿到检索内容、召回漏表、精选漏表、执行异常和结果差异。`referenceSqlInEvidence` 标识去空白和反引号、忽略大小写后检索文本中含有参考 SQL 的题，并给出排除此类题的对照。这是字符串检查，可能有误报或遗漏。`failStage` 和信号都只是复核线索。语料里可能存在模型没有检索到的示例，仍需单独检查。

## 离线测试

```powershell
Push-Location tools/dataset-gen
python -m unittest discover -s tests -p "test_rag_ablation.py"
Pop-Location
```
