# 怎么在 Langfuse 里看 DataAgent 的运行

搭建方法见 [AGENT_SETUP_LANGFUSE.md](AGENT_SETUP_LANGFUSE.md)。本文讲搭好以后怎么看。界面以 Langfuse 4.101 为准，菜单名称来自它的前端代码；版本不同时按钮位置可能略有差异。

## 1. 先理解数据长什么样

DataAgent 每次提问会上报一棵树：

```
graph-stream                  根 span：一次提问（输入是问题，输出是最终回答）
├ INTENT_RECOGNITION_NODE     节点 span：节点进入和退出时的状态字段（NodeIoRegistry 里配置的）
│ └ llm                       GENERATION：一次模型调用（完整 Prompt、回复、模型名、参数、token）
├ QUERY_ENHANCE_NODE
│ └ llm
├ SCHEMA_RECALL_NODE
│ └ llm                       schema 补全（内部有多轮工具调用，token 是累计值）
├ SQL_GENERATE_NODE
│ └ llm
├ SQL_GUARD_NODE              没有模型调用的节点，下面就没有 llm
…
```

| 名词 | 含义 | DataAgent 里对应 |
|---|---|---|
| Observation（步骤） | 树上的每一个节点都是一个 observation，类型有 SPAN、GENERATION 等 | 根、节点、llm 都是 |
| Trace | 一整棵树。**v4 里 trace 就是"没有父级的根步骤"**，不再单独存一条 trace 记录 | `graph-stream` |
| GENERATION | 模型调用类型的步骤，Langfuse 会单独显示模型、token、费用 | `llm` |
| token / 费用 | **只记在 `llm` 上**。一次提问的合计由 Langfuse 把树里所有 `llm` 加起来 | |

## 2. 左侧菜单

| 分组 | 菜单 | 用途 | 现在用不用 |
|---|---|---|---|
| | Home | 项目首页 | 偶尔 |
| | **Dashboards** | 看板：趋势和汇总 | ✅ |
| Observability | **Tracing** | 查看每一次运行和每一个步骤 | ✅ 最常用 |
| | Sessions / Users | 按会话、按用户归组 | 暂时为空：还没上报会话 id 和用户 id |
| | Topics / Alerts / Agents | 话题聚类、告警、Agent 视图（部分默认隐藏） | 暂不用 |
| Context management | Prompts / Skills | prompt 版本管理、技能 | 暂不用 |
| Evaluation | Playground / Scores / Evaluators / Human annotation / Datasets / Experiments | 调试 prompt、评分、自动评估、人工标注、评估集、实验 | 以后做评测时用 |
| （底部） | **Settings** | API Keys、**Model Definitions**（配价格）、LLM Connections、Members | 配价格时用 |

## 3. 看一次提问

1. **打开 Tracing**。默认**每个步骤一行**（根、节点、llm 混在一起），一次提问就有二三十行。
2. **只看提问**：加一个筛选条件，任选其一：
   - `name` = `graph-stream`：只显示真正的提问，推荐；
   - `Is root observation`：只显示每棵树的根。不过不属于任何节点的独立 `llm` 调用也是根，也会出现。
3. **点进一行**，左边是上面那棵树，右边是选中步骤的详情。
4. **点某个 `llm`**：
   - **Input**：按对话形式显示的 system / user 消息，就是这个节点真正发给模型的 Prompt；
   - **Output**：模型的原始回复；
   - 模型名、temperature、max tokens；token（input / output / total）；耗时；出错时显示红色状态和异常。
5. **点节点**：看节点进入和退出时的状态字段，可以判断数据在哪一步被改错了。
6. **切到时间线视图**（详情页里的 Timeline 一类切换）：每个步骤一条横条，一眼看出时间花在哪个节点、哪次模型调用上。

## 4. 常用的排查方式

| 想知道 | 怎么做 |
|---|---|
| 哪次模型调用最耗 token | Tracing 里筛选 `name` = `llm`，按 token 排序 |
| 哪个节点最慢 | 看板"各节点耗时 P95"；或者 Tracing 里筛选名字以 `_NODE` 结尾的步骤，按耗时排序 |
| 哪里出错了 | 筛选 level = ERROR；看板"出错的步骤" |
| 某个节点的 Prompt 是不是太长 | 打开那次提问，点该节点下的 `llm`，看 Input 和 input token |
| 重试了几次 | 同一节点出现多次（节点 span 上的属性 `data_agent.node_attempt` 是第几次） |
| 列表里只有一个 `llm` 的独立 trace 是什么 | 不在节点里发起的模型调用：会话标题、上下文摘要、SQL 执行后选择展示方式。点进去看 Input 就知道是哪个 |

## 5. 看板

如果按搭建指南第 5 节运行过 `tools/langfuse/create_dashboard.py`，Dashboards 里会有 **DataAgent 概览**：

| 组件 | 含义 |
|---|---|
| 提问次数 | `graph-stream` 的数量 |
| Token 合计 / 模型调用次数 / 费用合计 | 所有 GENERATION 的汇总。费用要先配价格（见第 6 节） |
| Token 消耗趋势 | 按时间统计的输入 / 输出 token |
| 提问耗时 | 一次提问的 P50 / P95 耗时 |
| 各节点耗时 P95 / 各节点执行次数 | 名字以 `_NODE` 结尾的步骤，按节点分组 |
| 出错的步骤 | level = ERROR 的步骤，按名字分组 |
| 按模型统计 token | 不同模型的 token 占比 |

看板右上角可以选时间范围。想自己加组件：在看板里新建 widget，数据来源（view）选 observations，再选指标（count、totalTokens、latency、totalCost 等）、聚合方式、分组维度（name、type、providedModelName 等）和筛选条件。

## 6. 显示费用

费用为 0，是因为 Langfuse 不知道你用的模型的单价：

1. Settings → **Model Definitions** → 新建；
2. 匹配规则填 `llm` 上显示的模型名（比如 `deepseek-flash`）；
3. 输入、输出单价按模型提供商官网的价格填，注意页面要求的单位；
4. 保存后，**新的**调用会显示费用，已有的不会补算。

## 7. 现在还没有的

| 功能 | 现状 |
|---|---|
| Sessions、Users | 还没上报会话 id、用户 id。要在根 span 上加 `langfuse.session.id`、`langfuse.user.id` |
| 工具调用明细 | schema 补全的工具调用还没有单独的 tool span，只能从 `llm` 的累计 token 看出总量 |
| 用户反馈 | 只有 1～5 星评分（见 7.1），还没有评论和原因标签 |
| 人工反馈后的恢复 | 恢复执行会开一条新的 trace（`graph-feedback`），和第一段没有关联 |

### 7.1 回答评分和追问路线

**评分**：用户在回答下方打的 1～5 星，以 score `user_rating`（NUMERIC，1～5，在 Settings → Scores Configs 里）写到这一轮最终那段执行的 trace 上。每轮只有一条，改分时覆盖。MySQL 的 `chat_feedback` 是权威数据，Langfuse 关闭或同步失败时这里会缺。

- 看某次回答的评分：打开 trace，右上角 Scores。
- 只看低分回答：Tracing 里加筛选 Scores → `user_rating` ≤ 2。
- 平均分趋势：看板里新建 widget，view 选 scores，指标 `avg(value)`，筛选 name = `user_rating`，按时间分组。

**追问路线**（trace 级 tag 和 metadata，问题改写、复用、SQL 生成节点执行完时写入）：

| tag | 含义 |
|---|---|
| `follow-up:NEW` / `REFINE` / `EXTEND` / `ABOUT_RESULT` | 这一轮判定的追问类型；会话的第一轮没有 |
| `route:REUSE` | 沿用了之前轮次的选表 |
| `route:FULL` | 走了完整流程 |
| `route:fallback` | 中途改走完整流程（还原失败、表不够、依据的那一轮不能复用），原因在 metadata `follow_up_fallback` |

两者可以一起筛选，例如 tag `route:REUSE` 加 `user_rating` ≤ 2，看复用出错的回答；或者分别筛 `route:REUSE` 和 `route:FULL`，比较耗时和费用。

## 8. 直接查数据（排查用）

v4 关闭了旧的查询接口。需要精确核对时，可以直接查 ClickHouse（在 Langfuse 部署目录下执行）：

```bash
P=$(grep '^CLICKHOUSE_PASSWORD=' .env | cut -d= -f2)
q() { docker compose exec -T clickhouse clickhouse-client --user clickhouse --password "$P" --format PrettyCompactMonoBlock -q "$1"; }
# 最近 5 次提问：步骤数、模型调用数、token
q "SELECT trace_id, min(start_time) st, count() spans, countIf(name='llm') llm_calls,
          sumIf(usage_details['total'], type='GENERATION') tokens
   FROM events_core WHERE service_name='data-agent' GROUP BY trace_id ORDER BY st DESC LIMIT 5"
# 某次提问的整棵树
q "WITH t AS (SELECT * FROM events_core WHERE trace_id='<trace_id>')
   SELECT c.name, c.type, p.name AS parent, round(dateDiff('millisecond', c.start_time, c.end_time)/1000, 2) AS sec,
          c.usage_details['total'] AS tokens
   FROM t c LEFT JOIN t p ON p.span_id = c.parent_span_id ORDER BY c.start_time"
```

完整的输入输出在 `events_full` 表的 `input`、`output` 列。
