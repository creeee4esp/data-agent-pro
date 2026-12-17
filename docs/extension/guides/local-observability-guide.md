# 本地运行观测指南

**任何可以访问后端或前端 API 代理的客户端都可以查看全部历史运行、正文和导出。** 没有登录、读者、密钥、用户或智能体隔离。筛选仅用于查找。旧读者配置不再限制访问。启动前确认机器、网络和代理的可达范围，避免公网及不受信网络。升级时先检查历史数据是否适合开放。归档可能包含用户问题、模型 Prompt、SQL、工具参数、业务查询结果及模型回复。已有脱敏不能保证识别自由文本中的所有秘密。请保护目录、下载文件和备份。

## 从提问到查看

1. 按 README 启动后端与 Nuxt，已有部署需重新构建或重启。业务问答仍需原有智能体、模型和数据源配置，业务 API 的密钥规则不变。
2. 在数据问答中用合成数据提问。工作流按 Run 记录一次任务，人工恢复可以产生新执行段。节点、模型尝试、工具和结果回传通过事件 ID、父事件与顺序关联。采集器写入本地事件、独立 JSON 正文和校验值。查询服务从归档构建索引，前端通过 /api/runs 读取。无需 Langfuse。
3. 进入通用设置 → 运行观测。总览 /agent-runs 展示状态、用量和趋势。历史运行 /agent-runs/records 支持分页、排序和条件查询。如仅看到当前智能体，清空筛选或重置。点击记录进入 /agent-runs/{runId}。
4. 时间线中选节点，点「查看正文」分别查看输入、自身输出和可用的合并状态。模型页签查看请求、响应、参数、用量和各次尝试。工具页签沿关联事件查看提议、解析参数、执行、结果及后续模型接收。没有触发的步骤没有记录。旧归档没有采集的正文无法补出。
5. Token 按实际模型尝试的 Usage 汇总，不再叠加节点或逻辑调用的同一份用量。留意缺失次数、来源和缓存命中，缺失不等于零。原有模型统计使用 legacy，归档统计不代表账单。
6. 历史页可导出当前页摘要 JSONL、筛选统计 CSV，详情页导出事件 JSONL。事件保留正文引用，正文按需单独读取。接口与 Python 示例见[查询手册](run-archive.md)。

## 默认设置和关闭方法

以下为 application.yml 中 spring.ai.alibaba.data-agent 下的生效默认值。外部配置可覆盖，变更后重启后端。

```yaml
run-recording:
  enabled: true
  managed: true
  query-enabled: true
  interactions-enabled: true
model-observability:
  enabled: true
  schema-tools-enabled: true
  usage-mode: legacy
```

仅停止 HTTP 读取和导出时将 query-enabled 设为 false。仅停止详细模型和工具交互时将 interactions-enabled 设为 false，节点正文仍可能含敏感信息。要关闭本地归档和模型旁路观测，将两组 enabled 及 query-enabled、interactions-enabled、schema-tools-enabled 设为 false。关闭不会删除历史。只隐藏前端不限制 API。外部 Langfuse 默认关闭，异步摘要沿用原有业务设置。

## 存储与排障

Windows 默认目录为 %LOCALAPPDATA%/DataAgentProMax/run-recording/journal。DATA_AGENT_DATA_ROOT 指定绝对根目录时使用其下 run-recording/journal。未设置该变量且用户目录已有 .data-agent/runs 时沿用旧目录。显式 run-recording.directory 优先。保持单实例独占写入同一目录，不要直接修改归档或放入 Git。

Run 目录内事件及正文通过 SHA-256 校验。查看详情的完整性和缺失项，业务成功不保证归档完整。异常退出、损坏或缺失时保留现场，核对磁盘空间、目录锁和备份。404 查看接口开关和引用，503 检查存储及校验。大正文点击后再加载，列表不请求正文。
