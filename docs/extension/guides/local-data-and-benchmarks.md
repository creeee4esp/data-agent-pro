# 本地数据与评测入口

Windows 默认根目录为 `%LOCALAPPDATA%\DataAgentProMax`。其他平台依次使用 `$XDG_DATA_HOME/DataAgentProMax`、`~/.local/share/DataAgentProMax`。要按实例或工作区隔离，在启动 Java 和 Python 前设置 `DATA_AGENT_DATA_ROOT`，值为仓库外的绝对路径，不再追加产品名。限制为服务账号可读写，数据不自动加密。不要使用公开同步目录或指回工作树的链接。

| 数据 | 相对于根目录 | 显式设置优先 |
|---|---|---|
| 运行记录 | run-recording/journal/每个 Run UUID 目录 | spring.ai.alibaba.data-agent.run-recording.directory |
| 上传 | uploads | spring.ai.alibaba.data-agent.file.path |
| SimpleVectorStore | vectorstore/vectorstore.json | spring.ai.alibaba.data-agent.vector-store.file-path |
| Chat、Embedding 缓存 | cache/llm-cache、cache/embedding-cache | benchmark.chat.cache-dir、benchmark.embedding.cache-dir |
| 召回评测 | benchmark-results/schema-benchmark | benchmark.report-dir，其他三类报告沿用相邻目录 |
| 模型对比、Schema 消融排程 | benchmark-results/model-comparison、benchmark-results/schema-ablation | DATA_AGENT_DATA_ROOT |
| Python 合成数据与统计 | dataset-gen/out 下的档位目录，隔离集为 isolated_m0/run-* | 自定义 out_dir 仍按原配置解析 |
| 知识任务草稿与缓存 | dataset-gen/knowledge/work、cache/knowledge | 正式评测语料仍受版本控制 |

采集和正文授权仍默认关闭。未指定根目录且已有 `~/.data-agent/runs` 时沿用旧归档。新旧 Run 不自动合并。事件、校验文件与正文必须一起保留，索引在内存中重建。下载由客户端选择保存目录，建议使用 run-recording/exports。日志沿用控制台，需要文件日志时显式设置 LOGGING_FILE_PATH 到外部 logs。不要把正文放在 uploads 或静态资源目录。

**升级已有安装**。先停写并备份。已有显式位置继续有效。旧 uploads、vectorstore、target 下的缓存与报告、tools/dataset-gen/out 和 knowledge/work 均不自动搬动。升级前将需要沿用的文件复制到新位置并逐文件比对 SHA-256，或显式配置原路径。未指定根目录时，统计与关系图读取端在新位置不存在时可读取原位置元数据。不要混用不同快照。按[运行归档指南](run-archive.md)在独立进程核对引用、完整性和索引。

## 按用途定位代码

| 用途 | 现入口 | 历史名称 |
|---|---|---|
| 节点与模型关联 | NodeTracingLifecycleListener、NodeModelTracingTest | P2 |
| Schema 工具交互追踪 | SchemaToolTrace | P3 |
| 模型成本与性能对照 | ModelComparisonBenchmarkIT、BenchmarkUsageMeter | P4BenchmarkIT、P4Meter |
| Schema 消融 | SchemaAblationPilot、SchemaAblationPilotTest | P5Pilot、P5PilotTest |
| 请求预算、账本 | PilotRequestBudget、PilotRequestBudgetTest、PilotBudgetLedger | P5Budget、P5BudgetTest、P5Ledger |
| 本地向量验收、同步 API 装配 | LocalEmbeddingSmokeIT、SynchronousObservedApi | P5EmbeddingIT、P5ObservedApi |
| 预建空库隔离初始化 | gen.isolated_m0、config/isolated_m0.yaml、--isolated-m0 | gen.p5、config/p5_m0.yaml、--p5-m0 |

在根目录检查路径和离线测试。避免使用 *IT 通配启动集成测试。

```powershell
.\mvnw.cmd -o -pl data-agent-management "-Dtest=LocalDataPathsTest,BenchmarkSelectionTest,SchemaAblationPilotTest,PilotRequestBudgetTest" "-Dspotless.skip=true" test
```

Maven 的 `-Dtest=` 建议使用新类名。保留四个旧测试入口，旧 IT 只接受单独显式选择以免重复请求。模型对比默认只生成计划，正式运行仍需独立授权。新旧参数冲突时拒绝执行。

| 当前 | 旧入口 |
|---|---|
| benchmark.model-comparison.plan / live / mockReport | benchmark.p4.plan / live / mockReport |
| BENCHMARK_MODEL_COMPARISON_APPROVED_CONFIG | BENCHMARK_P4_APPROVED_CONFIG |
| benchmark.schema-ablation.plan | benchmark.p5.plan |
| model-comparison.json、model-comparison-deepseek.json | p4-models.json、p4-deepseek.json |

默认方案放在模块 src/test/resources。指定自定义方案时传入原路径。源码参与计划指纹计算，重命名后必须重新核对计划，不能复用历史 LIVE 批准值。工具预算、模型参数、数据库标识、账本 scope、进度文件 p5-progress.jsonl 和遥测 scope 保持原协议。旧入口本版本保留，先迁移外部脚本并核实无人使用，再在后续不兼容版本中单独评审移除。

设计依据见 [ADR-021](../decisions/ADR-021-local-data-layout.md)。Git 忽略只保护常规未跟踪文件。提交前逐项检查暂存区，勿强制添加本机数据或复制整个报告目录。
