# 如何查询、还原和导出一次 Agent 运行

> 2026-12-14 更新。当前路径及旧入口兼容说明见[本地数据与评测入口](local-data-and-benchmarks.md)。

这个功能适合回答“哪次请求用了这个模型”“表补全工具实际返回了什么”“哪一个节点最慢”。归档保存真实执行记录，不自动评判答案正确率。详见 [存储决策](../decisions/ADR-020-run-archive.md)。

## 开启前

使用单个服务实例和独立的本地持久目录，要求文件锁和同卷硬链接可用。目录只允许服务账号及获授权运维读取、写入。建议使用磁盘加密、加密备份、TLS 和反向代理限流。禁止把归档放在静态资源目录或 Git 仓库。未实现正文应用层加密。检查代理和日志采集规则，关闭请求头、正文及 URL 查询内容打印。自由文本、SQL 与结果仍可能含个人信息，先确认采集范围。

当前仓库默认开启本地完整采集和 HTTP 查询。归档没有身份或会话访问限制，所有能访问服务的人都可以读取和导出历史记录。启动前请阅读[本地运行观测指南](local-observability-guide.md)。旧读者配置不再提供保护。

## 在线调用与查询

已有 Agent、数据源、模型和检索配置需能正常工作。下面示例会实际发起业务请求，请只在获授权的合成测试环境使用。Python 的 requests 默认客户端在此示例中禁止重定向，不记录请求头。多人部署还需在入口层验证身份、隔离项目并保护会话。

```python
import os, requests
base = os.environ["DATA_AGENT_URL"].rstrip("/") + "/api"
api = {"X-API-Key": os.environ["AGENT_API_KEY"]}
with requests.get(base + "/stream/search", headers=api, stream=True, timeout=180,
                  allow_redirects=False, params={"agentId": "1", "conversationId": "synthetic",
                  "query": "按品类汇总合成订单实付金额"}) as s:
    s.raise_for_status()
    for line in s.iter_lines():
        if line.startswith(b"event:complete") or line.startswith(b"event:error"):
            break

def get(path="", **params):
    r = requests.get(base + "/runs" + path, params=params,
                     allow_redirects=False, timeout=300)
    r.raise_for_status()
    return r

runs = get(agent="1", session="synthetic", model="deepseek-flash", limit=20).json()
# 并发任务须核对开始时间及运行标识，不能仅凭第一条推断归属
rid = runs[0]["runId"]
tree = get("/" + rid).json()
timeline = get(f"/{rid}/events", offset=0, limit=200).json()
nodes = get("/statistics/node", run=rid).json()
attempts = get("/rows/attempt", run=rid, operation="STREAM").json()
tools = get("/rows/all", run=rid, tool="describe_tables").json()
if tools:
    link = tools[0]["start"]["interaction"]
    rounds = get("/rows/all", run=rid, toolId=link["toolCallId"]).json()
    # 按同一运行内的正文引用取回原始参数
    ref = tools[0]["start"]["input"]["id"]
    proposal = get(f"/{rid}/payload/{ref}").json()
```

| GET 路径（相对 /api/runs） | 返回与用法 |
| --- | --- |
| 根路径 | 摘要数组，含运行状态、模型集合、用量和完整性。 |
| /{id} | run、events、children、rows、issues。children 从父事件 ID 指向子事件 ID 列表。详情不内联正文。 |
| /{id}/events | 按序号分页。只传 offset 和 limit。 |
| /rows/{kind} | node、model、attempt、tool、execution、delivery 或 all。execution 在此指工具执行。用 nodeId 精确定位节点实例，executionId 定位工作流执行段。 |
| /{id}/payload/{ref} | 单份校验通过的 JSON。只能用此 Run 实际引用的 UUID，不能传路径。 |
| /statistics/{by} | run、node、nodeId、model、tool 分组。模型组键含运行模式、工作流、来源、供应商和模型。 |
| /export/events?run={id} | JSONL，首行含版本、摘要和问题，其后逐行事件，正文另取。单次约 8 百万字符上限，超限使用时间线分页。 |
| /export/summaries 或 /export/{by} | 前者为筛选后的 JSONL 摘要，后者为对应维度 CSV 统计。 |

分页默认 50，最多 200，offset 最大 1,000,000。运行排序 sort 取 newest、oldest、duration 或 tokens。行按运行排序、运行内按序号。统计按分组键排序后分页。运行筛选有 run、agent、session、mode、experiment、group、question、status、integrity、from、until、minMs、maxMs、minTokens、maxTokens。时间取 UTC ISO Instant 左闭右开。数值范围含端点。含缺失总量的 Run 不参与 Token 范围筛选。行条件有 model、provider、source、operation（CHAT、STREAM、EMBEDDING）、node、nodeId、tool、executionId、callId、toolId、rowStatus、temperature、maxTokensParam、minRowMs、maxRowMs。字符串精确匹配，组合条件要在同一行满足。按工具完成状态筛选使用 execution，提议行自身来自开始事件。404 表示记录或引用不存在，400 表示请求参数有误，503 需检查归档目录和日志。

## 还原与统计口径

```text
生产主图 → Run / Node / Model / Tool 采集 → Event + Payload
    → 本地独占追加目录 → 内存查询投影 → Java Service → HTTP / JSONL / CSV
    ↘ OTel Context 关联，原有 Span 与 Langfuse 导出独立配置
```

- 从 RUN_STARTED.input 取问题，EXECUTION_STARTED.input 取该段配置，EXECUTION_ENDED.output 取最终结果。WAITING_FOR_USER 只结束当前段。RUN_RESUMED 延续 runId，使用不同 executionId。
- NODE_STARTED.input 是节点收到的状态，NODE_ENDED.output 是自身增量。NODE_STATE_MERGED.mergedState 才是框架 after 提供的合并态，parentEventId 指向结束事件。无确定配对、并行或提前退出时可以缺失。按 nodeExecutionId 关联，不用名字推断。
- MODEL_CALL_STARTED 是逻辑调用，MODEL_ATTEMPT_STARTED.input 是请求，终态 output 提供响应及 Usage。promptHash 对脱敏后请求 messages 的紧凑 JSON 求 SHA-256，可用于追踪实际消息变化。流式正文为重组结果。按 modelCallId 和 modelAttemptId 区分重试。仅按唯一且已经结束的非本地拒绝尝试统计 HTTP 和供应商用量。不推断未闭合请求是否到达，也不把缓存重放计入 HTTP。
- TOOL_CALL_PROPOSED.input 包含原始参数，TOOL_ARGUMENTS_PARSED.output 给出解析后参数。检查 TOOL_BUSINESS_ENTERED、TOOL_RAW_RESULT 和 TOOL_EXECUTION_*。DELIVERY_STARTED.input 是返回模型的消息。沿 interaction.toolCallId、toolExecutionId、modelCallId、receiverCallId 及接收尝试 modelAttemptId 追踪多轮。历史结果可能多次随请求发送。
- 默认包含不完整记录，建议研究时指定 integrity=COMPLETE 并检查 interactionCapture、collection、missingUsage 和各引用状态。完整性分母是组中不同 Run 数，表示已启用范围的存储完整性。运行统计按匹配的整次运行汇总，其他统计只使用匹配行。Run 耗时是首事件到最终结束的墙钟差，含等待。节点、HTTP、工具分别使用自身 durationNs。平均与最近秩 P50/P95 只取有非负时长的实例，分母 timed。失败包含 FAILED、TIMED_OUT、INTERRUPTED，取消单列。repeatedNodes 为 attempt 大于一，repeatedAfterFailure 为同名节点上一次失败后的再次执行，无法由此证明框架自动重试。
- Token 列分别累加已报告值，全缺失为 null，missingUsage 统计总数未知的已结束 HTTP 尝试。部分字段缺失时逐行检查 usage。缓存命中是输入的子集。工具不独占某次模型的 Token。工具次数为有终态且未拒绝的执行包装调用，实际业务进入另查 BUSINESS_ENTERED。回传成功表示接收请求成功，不证明模型采用了结果。

## 离线复用与导出

在发起原 GraphService 业务调用的上下文中绑定实验身份，不创建第二套图。

```java
try (var scope = new RunProfile("exp-1", "A", "q1", "fixture-v1", "fixture", "graph-v1").open()) {
    graphService.nl2sql("按品类统计合成订单", "1");
}
var summaries = query.list(Map.of("experiment", "exp-1"));
var tree = query.tree(summaries.get(0).runId());
var stats = query.statistics("node", Map.of("run", tree.run().runId().toString()));
```

```python
from io import StringIO
import pandas as pd
events = [__import__("json").loads(line) for line in get("/export/events", run=rid).text.splitlines()]
df = pd.read_csv(StringIO(get("/export/node", run=rid).text))
print(df[["key", "count", "total", "p95Ns"]])
```

## 维护

- 在部署时可从已核实的构建信息注入 JVM 属性 dataagent.build.commit 和 dataagent.build.dirty。未提供时为 unknown。数据集指纹和工作流版本由实验调用者提供，配置快照是段开始时的值。实际模型参数、可用工具以请求正文为准。
- 目录内每个 UUID 子目录存放 event、event.sha256、正文 UUID.json。检查 .failed、孤立正文及 .part。不要编辑、拼接、跳号、删除 .writer 或自动重放模型。使用受信副本和 RunQueryService.rebuild() 重建索引并重新校验。只读进程可用 new RunQueryService(new RunJournal(new FileRunStore(path))) 读取静止副本。运行中只在同一 JVM 使用单例服务。
- 使用 new ArchiveMaintenance(files, settings.getRunRecording()).preview(Instant.now()) 查看容量、低空间、损坏候选和过期清单。巡检有全量读取开销，建议在低峰使用。默认 90 天、512 MiB 低空间阈值。停写、独占目录后调用 archive(id, existingColdRoot) 复制过期完整运行，校验后发布，不替换同名归档。失败时保留 pending 目录。如需清理热索引，先核对 preview 清单和冷副本，关闭所有写入者后再显式调用 ArchiveMaintenance.retire(settings.getRunRecording(), id, existingColdRoot)。它重新独占热目录，逐份复验并比对冷副本，将整条过期 Run 连同正文移动到热目录内的 .retired，保留文件，不释放磁盘空间。没有删除接口或自动删除。故障时保留现场、检查 NTFS 权限及空间、恢复备份后再重建。
