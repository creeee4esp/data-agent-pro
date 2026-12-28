# Spec：问答轮次、轮次产物与多轮追问

- 日期：2026-12-28
- 状态：阶段一、三已按旧方案实现（本地提交 T1～T6）；多轮上下文按本文 5.4、5.5 重新设计，待实现
- 读者：负责实现的开发者
- 相关文档：
  - [多轮追问讨论稿](2026-12-23-follow-up-turns-discussion.md)：需求和可选方案。本文确定其中 Q1～Q7 的做法
  - [问答轮次与评分讨论稿](2026-12-28-chat-turn-and-feedback-discussion.md)：本文沿用其 `chat_turn` 状态机和 `chat_feedback` 设计，用产物表代替其中的 `chat_turn_snapshot`
  - [暂停与引导](2026-12-22-run-pause-steer-spec.md)、[节点回退](2026-12-22-rewind-router-spec.md)

第 9 节列出了写本文时没有逐一核对代码的地方，实现前先确认。

## 1. 目标

1. 让"一轮问答"成为数据里真实存在的对象。一个问题从提出到回答结束是一轮，暂停、审批、回退都属于同一轮。
2. 每轮最终采用的计划、选表、SQL、结果由后端保存成结构化的产物，不依赖前端，也不依赖图的 checkpoint。
3. 给模型的多轮历史和摘要都从轮次和产物生成，不再单独维护一份聊天记忆。
4. 在此基础上实现多轮追问：判断新问题和之前某一轮的关系；属于"改条件"的追问，沿用那一轮的表，在那一轮 SQL 的基础上修改，跳过召回、选表和可行性评估。

## 2. 分阶段与范围

| 阶段 | 内容 | 本文 |
|---|---|---|
| 一 | 轮次和产物：建表、写入、多轮历史改为从产物生成、停用 Spring AI 聊天记忆。对用户的行为基本不变 | 第 4、5 节 |
| 二 | 回答评分：按 12-28 讨论稿第 4、5 节实现，评分挂在轮次上 | 只定表结构，不展开 |
| 三 | 多轮追问：判断追问、复用上一轮的产物、兜底 | 第 6 节 |

不做：

- 跨会话复用；跨轮回退（回到两轮之前重新分支）
- 第一版不执行"扩展（EXTEND）"和"追问结果（ABOUT_RESULT）"两种路线：会识别并记录，但按完整流程执行
- Python、图表等产物类型（第 4.3 节说明怎么扩展）

## 3. 需求

| 编号 | 需求 |
|---|---|
| R1 | 用户每提一个新问题，后端创建一个轮次；暂停、恢复、回退、审批都不创建新轮次 |
| R2 | 一个会话同一时间最多一个未结束的轮次 |
| R3 | 每轮最终采用的产物由后端保存；重试和回退产生的旧版本不保留 |
| R4 | 给模型的多轮历史包含之前轮次的口径、用表、SQL 和结果形状，不只是问题和计划文本 |
| R5 | 页面上的轮次和模型历史里的轮次一一对应，包括没有计划输出的轮次 |
| R6 | 追问是否复用上一轮由代码规则决定，依据是模型输出的"相对之前某一轮改了什么" |
| R7 | 复用的判断错了时能自动回到完整流程，不能在不够用的表上硬写 SQL |
| R8 | 用户能看到这一轮复用了什么，并能一键要求完整重新分析 |
| R9 | 已有会话的多轮历史不丢失 |

## 4. 数据模型

### 4.1 总览

```
chat_session                    会话（已有，不变）
  └ chat_turn                   轮次（新增）
       ├ chat_turn_artifact      产物（新增）
       ├ chat_message            展示记录（已有，新增 turn_id）
       └ chat_feedback           评分（阶段二新增，见 12-28 讨论稿）
chat_context_summary            早期轮次的摘要（已有，覆盖范围改为按轮次号）
spring_ai_chat_memory           停止使用（数据迁移到轮次和产物后保留表，不再读写）
```

### 4.2 chat_turn

```sql
CREATE TABLE IF NOT EXISTS chat_turn (
  id VARCHAR(36) NOT NULL COMMENT '轮次ID(UUID)',
  session_id VARCHAR(36) NOT NULL COMMENT '会话ID',
  turn_no INT NOT NULL COMMENT '会话内轮次号，从 1 开始',
  question TEXT NOT NULL COMMENT '用户原话',
  status VARCHAR(16) NOT NULL COMMENT 'RUNNING/PAUSED/WAITING_REVIEW/COMPLETED/FAILED/CANCELLED/EXPIRED',
  thread_id VARCHAR(36) DEFAULT NULL COMMENT '当前的图执行ID，回退分叉后更新',
  trace_id VARCHAR(32) DEFAULT NULL COMMENT '最终那段 Langfuse trace，正常完成时写入',
  parent_turn_id VARCHAR(36) DEFAULT NULL COMMENT '追问依赖的轮次（逻辑关联）',
  follow_up_type VARCHAR(16) DEFAULT NULL COMMENT 'NEW/REFINE/EXTEND/ABOUT_RESULT，阶段三才写',
  create_time DATETIME(3) NOT NULL COMMENT '创建时间，由 Java 传入',
  finish_time DATETIME(3) DEFAULT NULL COMMENT '进入终态的时间，包含用户暂停和等审批的时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_turn_session_no (session_id, turn_no),
  KEY idx_turn_thread (thread_id),
  KEY idx_turn_status (status),
  CONSTRAINT fk_turn_session FOREIGN KEY (session_id) REFERENCES chat_session (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '问答轮次';
```

- `chat_turn` 只放身份、顺序、状态和关联，不放内容。
- `follow_up_type` 和 `parent_turn_id` 是这两项信息的唯一来源，ROUTE 产物里不重复存。
- 终态：COMPLETED、FAILED、CANCELLED、EXPIRED。状态转换见 5.1。

### 4.3 chat_turn_artifact

```sql
CREATE TABLE IF NOT EXISTS chat_turn_artifact (
  id BIGINT NOT NULL AUTO_INCREMENT,
  turn_id VARCHAR(36) NOT NULL COMMENT '轮次ID',
  kind VARCHAR(32) NOT NULL COMMENT '产物类型',
  step_no INT NOT NULL DEFAULT 0 COMMENT '计划步骤号，0 表示整轮级别',
  payload_version INT NOT NULL DEFAULT 1 COMMENT 'payload 结构版本',
  payload JSON NOT NULL COMMENT '产物内容，结构由 kind 和 payload_version 决定',
  update_time DATETIME(3) NOT NULL COMMENT '最后写入时间，由 Java 传入',
  PRIMARY KEY (id),
  UNIQUE KEY uk_artifact (turn_id, kind, step_no),
  KEY idx_artifact_kind_time (kind, update_time),
  CONSTRAINT fk_artifact_turn FOREIGN KEY (turn_id) REFERENCES chat_turn (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '轮次产物';
```

`step_no` 用 0 而不是 NULL：MySQL 唯一约束里 NULL 互不相等，会允许重复。

时间列都不设数据库默认值，由 Java 传入，沿用 `ChatContextSummaryMapper` 的约定，这样 MySQL 和 H2 行为一致。实际的建表语句以 `schema.sql`、`schema-h2.sql` 和 `sql/upgrade/2026-12-28-chat-turn.sql` 为准。

产物类型和 payload（payload_version = 1）：

| kind | 级别 | 阶段 | payload |
|---|---|---|---|
| PLAN | 整轮 | 一 | `{"thoughtProcess": "...", "steps": [{"step": 1, "tool": "SQL", "instruction": "..."}]}` |
| STEERING | 整轮 | 一 | `{"items": [{"seq": 1, "text": "...", "atNode": "...", "time": "..."}]}`，结构同图状态里的 `USER_STEERING` |
| SCHEMA | 整轮 | 一 | `{"dialect": "mysql", "tables": [{"name": "...", "columns": ["..."]}], "reason": "..."}`。只存表名、选中的列名和选表原因：复用时按表名重新生成完整的表结构和语义模型提示（见 6.5），不存快照 |
| SQL | 步骤 | 一 | `{"instruction": "步骤说明", "sql": "..."}` |
| RESULT | 步骤 | 一 | `{"columns": ["..."], "rowCount": 12, "rows": [[...]], "truncated": false}`，`rows` 最多 `turn.result-max-rows` 行（默认 20）。多轮历史只给最近一轮带前几行（见 5.4） |
| ANSWER | 整轮 | 一 | `{"text": "..."}`：`FINAL_ANSWER` 的内容，例如闲聊回复、可行性评估给出的"无法回答"原因，截断到 1,000 字 |
| QUERY | 整轮 | 三 | `{"resolvedQuery": "...", "understanding": "..."}`：问题改写的结果和它对问题的理解 |
| ROUTE | 整轮 | 三 | `{"changes": [...], "needsNewData": false, "aboutPreviousResult": false, "rule": "R-REFINE", "executed": "REUSE", "reused": ["SCHEMA", "SQL#1"], "skippedNodes": [...], "userForced": false, "fallback": null}` |

扩展原则：内容属于"这一轮产出了什么"的，加一个产物类型，不改表；有自己生命周期的（可以修改、要同步到外部、要定时执行），才新建表。例如以后的 CHART、PYTHON、CLARIFICATION 都是产物类型，评分和结果订阅则各自建表。

### 4.4 chat_message

```sql
ALTER TABLE chat_message ADD COLUMN turn_id VARCHAR(36) DEFAULT NULL COMMENT '轮次ID' AFTER session_id;
ALTER TABLE chat_message ADD INDEX idx_message_turn (turn_id);
```

- 旧消息的 `turn_id` 为空，照常展示。
- 后端逻辑不读 `chat_message`，它只用于页面展示。
- 用户消息改由后端在创建轮次时写入，见 5.2。

### 4.5 chat_context_summary

```sql
ALTER TABLE chat_context_summary
  CHANGE covered_turns covered_until_turn_no INT NOT NULL DEFAULT 0 COMMENT '摘要覆盖到第几轮（含）';
```

现在的 `covered_turns` 是按聊天记忆里的条数计算的。迁移时，旧记忆按顺序一对一转成轮次（见 5.7），所以旧值可以直接当作轮次号沿用。

### 4.6 chat_feedback

阶段二按 [回答评分 spec](2026-12-21-answer-rating-spec.md) 建表，`turn_id` 唯一。评分不是轮次产物，不进多轮历史和摘要。

### 4.7 规则

以下规则是整个设计成立的前提，实现和代码评审时逐条对照：

1. **一个会话同一时间最多一个未结束的轮次。** 创建新轮次时，先结束上一个未结束的轮次（见 5.1）。所以"最新一轮"总是唯一的。
2. **一轮里的所有执行共用一个 `turn_id`。** `TURN_ID` 在开始时写进图的状态。回退分叉会复制状态，所以 `turn_id` 会跟着带过去。
3. **每个（轮次, 类型, 步骤）只保留一份产物，后写入的覆盖先写入的。** 写入新的 PLAN 时，先删掉这一轮所有的步骤级产物（见 5.3）。
4. **只有 COMPLETED 的轮次的产物会被读取**，包括多轮历史、追问复用和评分。其他状态的轮次，产物可能不完整。
5. **复用时把产物复制到本轮，不引用别的轮次。** 每轮的产物都是完整的，读取时不用顺着依赖一轮轮往回找。
6. **后端逻辑只读轮次和产物。**
7. **状态用条件更新来改。** 例如 `WHERE id = ? AND status = 'RUNNING' AND thread_id = ?`，这样过期的回调不会覆盖新状态。
8. **多轮历史和摘要都是派生数据**，可以从轮次和产物重新生成。

## 5. 阶段一：轮次和产物

### 5.1 轮次的生命周期

新建 `TurnService`，所有状态变更都通过它，用条件更新实现。`GraphServiceImpl` 里的调用点如下：

| 事件 | 位置 | 变更 | 条件 |
|---|---|---|---|
| 新问题 | `handleNewProcess` 开头 | 在一个事务里：锁会话行（`SELECT … FOR UPDATE`）→ 结束上一个未结束的轮次 → 插入新轮次（`turn_no` = 最大值 + 1，RUNNING，`thread_id`）→ 插入用户消息 | 见下方"上一个未结束的轮次" |
| 暂停 | `pauseStreamProcessing` 暂停成功后 | → PAUSED | 当前是 RUNNING，`thread_id` 一致 |
| 恢复（不回退） | `resume` | → RUNNING | 当前是 PAUSED |
| 恢复并回退分叉 | `resume` 的分叉分支 | → RUNNING，`thread_id` 改为新的 | 当前是 PAUSED，`thread_id` 是旧值 |
| 停下等审批 | `handleStreamComplete` 中 `awaitingHumanFeedback` 为真 | → WAITING_REVIEW | 当前是 RUNNING |
| 审批后继续 | `handleHumanFeedback` | → RUNNING | 当前是 WAITING_REVIEW |
| 正常完成 | `handleStreamComplete` 其余情况 | → COMPLETED，写 `trace_id`、`finish_time` | 当前是 RUNNING，`thread_id` 一致 |
| 出错 | `handleStreamError` | → FAILED | 当前未结束 |
| 停止、客户端断开 | `stopStreamProcessing` | → CANCELLED | 当前未结束 |
| 暂停超时 | `cleanupExpiredPausedRuns` | → EXPIRED | 当前是 PAUSED |
| 服务启动 | 启动时执行一次 | RUNNING、PAUSED → EXPIRED | 暂停记录只存在内存里，重启后已无法恢复。WAITING_REVIEW 不变，因为它的 checkpoint 还在，重启后仍可审批 |

**上一个未结束的轮次**（新问题到来时）：

- PAUSED：作废暂停的运行（现有的 `discardPausedRun`），→ CANCELLED；
- WAITING_REVIEW：释放它的 checkpoint，→ CANCELLED；
- RUNNING：先按"停止"处理（`stopStreamProcessing`），→ CANCELLED。前端在运行中通常不允许发新问题，这里只是保底。

**轮次怎么找**：恢复和审批请求只带 `threadId`，按 `chat_turn.thread_id` 找到轮次，前端不用改这两个请求。

**没有会话行的请求**：`conversationId` 对应不到 `chat_session` 时（比如直接调 API、自己生成 conversationId 的客户端），自动创建一条 `chat_session`，`agent_id` 取请求里的值，标题取问题的前 50 个字。这样每个 conversationId 都有会话行，外键始终成立。

**非流式接口**：`GraphServiceImpl.nl2sql()` 没有会话，不创建轮次；状态里没有 `TURN_ID`，产物记录器不做任何事。

### 5.2 TURN_ID、SSE 事件和用户消息

- 新增状态 key `TURN_ID`（KeyStrategy.REPLACE），在 `handleNewProcess` 里和 `AGENT_ID` 一起作为初始输入。
- 新增 SSE 事件 `GraphEventType.TURN_STARTED`，携带 `turnId` 和 `turnNo`。在 `handleNewProcess` 创建轮次后、开始执行图之前发出。
- **用户消息由后端写入**，和创建轮次在同一个事务里。前端的 `sendMessage` 不再调用保存接口保存用户消息。
  - 会话标题现在由前端保存第一条消息时的 `titleNeeded` 触发。改成后端在 `turn_no = 1` 时触发同样的标题生成（第 9 节第 5 项）。
- 前端之后保存的 timeline、text、error 消息带上 `turnId`。保存消息的接口增加可选的 `turnId` 字段，后端校验它属于该会话。

### 5.3 产物记录器

新建 `TurnArtifactRecorder`，作为图的生命周期监听器，和现有的 `NodeTracingLifecycleListener` 一样，通过 `CompileConfig.withLifecycleListener` 注册。

节点代码不感知持久化。记录器在节点执行完时，从状态里取出值，写成产物。从状态里取什么、存成什么，集中登记在一张表里，做法同 `NodeIoRegistry`：

| 节点执行完 | 读取的状态 key | 写入的产物 |
|---|---|---|
| `TABLE_RELATION_NODE` | `TABLE_RELATION_OUTPUT`、`DB_DIALECT_TYPE`，以及选表输出里的 `reason` | SCHEMA |
| `PLANNER_NODE` | `PLANNER_NODE_OUTPUT` | PLAN |
| `SQL_EXECUTE_NODE`（这一步执行成功时） | `SQL_GENERATE_OUTPUT`、`SQL_EXECUTE_NODE_OUTPUT` 里这一步的结果（key 为 `step_<n>`）、计划步骤号 | SQL、RESULT（`step_no` = 这一步的步骤号） |
| `INTENT_RECOGNITION_NODE`、`FEASIBILITY_ASSESSMENT_NODE` | `FINAL_ANSWER`（有值时） | ANSWER |
| `QUERY_ENHANCE_NODE`（阶段三） | `QUERY_ENHANCE_NODE_OUTPUT` 的 `canonical_query`、`understanding`；`FOLLOW_UP_DECISION` | QUERY；有路线时写 ROUTE |
| `TURN_REUSE_NODE`（阶段三） | 同 `TABLE_RELATION_NODE`，`reason` 取依据那一轮的；`FOLLOW_UP_DECISION` | 成功时 SCHEMA；ROUTE |
| `SQL_GENERATE_NODE`（阶段三，兜底时） | `FOLLOW_UP_DECISION` | ROUTE |

STEERING 不经过记录器，在 `resume` 里收到提示时通过 `TurnService.recordSteering` 写入（覆盖写，内容是合并后的全部提示）。

**怎么判断一步 SQL 执行成功**：`SqlExecuteNode` 只在成功时把 `PLAN_CURRENT_STEP` 加 1；失败时步骤号不变，流程回到 SQL 生成重试。所以记录器在 `before()` 记下执行前的步骤号 n，`after()` 里步骤号变成 n+1 才写 SQL#n、RESULT#n。只看 `after()` 的状态会把失败的 SQL 记到上一步。

**覆盖写**只用标准 SQL，MySQL 和 H2 一套写法：先 `UPDATE`；影响 0 行再 `INSERT`；`INSERT` 撞上并发写入的同一行（唯一约束冲突）时再 `UPDATE` 一次。H2 的 `payload` 列用 `TEXT`：H2 的 `JSON` 列收到字符串参数时会存成 JSON 字符串，读回来不是原对象。

**写入新的 PLAN 时，先删掉这一轮所有的步骤级产物**（`step_no > 0`）：步骤产物总是在计划之后产生，计划变了旧步骤就作废，之后执行的步骤会重新写入。

这样做以后，下面几种情况都不用单独处理：
- SQL 重试、计划修复会覆盖旧版本；
- 用户拒绝计划后，`PLANNER_NODE` 重跑，新计划覆盖旧计划。现在的 `restartLastTurn` 也就不需要了；
- 回退重跑的节点会覆盖旧产物；回退到计划及更早的步骤时，旧的步骤产物随新计划一起清掉。

正常完成时不需要再清理任何产物。

写入失败只记 warn 日志，不影响本次回答。代价是这一轮的产物可能不完整，下一轮追问时会因为缺产物而按新问题处理（见 6.4）。

`REPORT_GENERATOR_NODE` 会把中间结果写成 null，所以记录器必须在前面那些节点执行完时就取值，不能等到运行结束再读状态。

### 5.4 多轮历史

`MultiTurnContextManager` 改为从轮次和产物生成历史。原来的 PendingTurn（存在内存里的本轮问题和计划）去掉：

| 现有调用 | 新做法 |
|---|---|
| `beginTurn` | 删除，由 `TurnService` 创建轮次代替 |
| `appendPlannerChunk` | 删除，由 PLAN 产物代替 |
| `addSteering` | 改为写 STEERING 产物 |
| `resetPlannerOutput` | 删除。回退后 `PLANNER_NODE` 重跑会覆盖 PLAN 产物 |
| `finishTurn` | 删除，由 `TurnService` 的"正常完成"代替 |
| `discardPending` | 删除，由轮次的 CANCELLED 和 EXPIRED 代替 |
| `restartLastTurn` | 删除，原因同上 |
| `buildContext` | 改为读产物，见下文 |

`buildContext(sessionId)` 生成模型能看到的全部多轮上下文，只有两层：

1. **摘要**：覆盖第 1 轮到第 `covered_until_turn_no` 轮（见 5.5）；
2. **最近几轮原文**：摘要之后的 COMPLETED 轮次，每轮一张卡片，按轮次号排序。

意图识别、证据召回、问题改写、可行性评估看到的是同一份上下文。指代消解、问题增强、判断追问都从这份上下文来，不再另给"追问候选"。

#### 卡片

每行只在有内容时出现，顺序固定：

| 行 | 内容 | 来源 | 上限 |
|---|---|---|---|
| 问 | 用户原话；运行中补充的提示、依据了哪一轮，写在括号里 | `chat_turn.question`、STEERING、`parent_turn_id` | 不截断 |
| 理解 | 指代怎么消解、用了哪条业务知识、口径怎么定 | QUERY.`understanding` | 100 字 |
| 口径 | 改写后的完整问题 | QUERY.`resolvedQuery` | 不截断 |
| 选表 | `表名(选中的列)`，多张表用"；"分隔 | SCHEMA.`tables` | 不截断 |
| 原因 | 为什么选这些表和列、怎么关联 | SCHEMA.`reason` | 100 字 |
| 思路 | 规划的整体思路 | PLAN.`thoughtProcess` | 150 字 |
| 第 k 步 SQL | 压成一行 | SQL | 每步 1,500 字 |
| 第 k 步结果 | 行数和列名；**只有最近一轮**再带前几行数据 | RESULT | 数据行合计 500 字 |
| 回复 | 闲聊回复、无法回答的原因 | ANSWER | 300 字 |

- 复用的轮次，选表和原因与依据的那一轮相同时，写"选表：同第 N 轮"，不重复。
- 不写：逐条的计划步骤（和 SQL 重复）、表的完整结构、报告正文。
- 从旧聊天记忆迁移来的轮次只有一段 `legacyText`，写成"思路"那一行。
- 闲聊、可行性评估判断无法回答的轮次只有"问"和"回复"两行（满足 R5）。

例子（第 3 轮是最近一轮，复用了第 2 轮）：

```
第 2 轮问：只看华东地区的
  理解："只看华东"是在第 1 轮的基础上加地区条件；华东按 dim_region 的大区划分
  口径：统计 2025 年华东地区各月的销售额
  选表：ads_trade_province_sales_monthly(stat_month, receiver_province, sales_amount)；dim_region(province, region)
  原因：第 1 轮的月度表没有地区字段；省份月度销售表带收货省份，经 dim_region 映射到大区
  思路：按省份关联大区筛选华东，按月汇总
  第 1 步 SQL：SELECT a.stat_month, SUM(a.sales_amount) … WHERE r.region = '华东' AND a.stat_month BETWEEN '2025-01' AND '2025-12' GROUP BY a.stat_month …
  第 1 步结果：12 行（stat_month, sales_amount）
第 3 轮问：只看6月以后的呢（在第 2 轮基础上修改）
  理解：沿用第 2 轮的华东和月度口径，"6月以后"指 2025-07 至 2025-12
  口径：统计 2025 年 7 月至 12 月华东地区各月的销售额
  选表：同第 2 轮
  第 1 步 SQL：SELECT a.stat_month, SUM(a.sales_amount) … AND a.stat_month BETWEEN '2025-07' AND '2025-12' …
  第 1 步结果：6 行（stat_month, sales_amount）：2025-07 1207493.20；2025-08 1425050.00；……
```

#### 卡片里的"理解"从哪来

不额外调用模型。需要说明"为什么这样做"的节点，在已有的 JSON 输出里多给一个简短字段，和它说明的产物存在一起：

| 节点 | 字段 | 存到 |
|---|---|---|
| 问题改写 | `understanding`（新增） | QUERY |
| 选表 | `reason`（新增，改 `mix-selector.txt` 和 `fineSelect` 的解析） | SCHEMA |
| 规划 | `thought_process`（已有） | PLAN |

其他节点不输出：意图识别、表召回、SQL 校验和执行没有需要说明的判断；可行性评估判为无法回答时，原因已经是 ANSWER；SQL 本身就是最准确的记录；召回到的业务知识怎么用，由问题改写的 `understanding` 说明。

这些字段随节点的 JSON 流式输出，用户在节点块里也能看到。暂停、回退后节点重跑，产物覆盖写，保留最终采用的那一版。

#### 放在 prompt 的什么位置

卡片生成后不再变化，两次摘要之间多轮上下文只会在末尾追加。所以各节点 prompt 的"正式输入"按"多轮历史 → 当前时间 → Evidence → 最新输入"排列，多轮历史在前，同一会话连续提问时有机会命中 prompt 缓存。

- 历史为空时返回 `"(无)"`。
- 摘要落后（失败或还没跑完）时，原文最多放最近 `context-summary.max-raw-turns` 轮，更早的省略，并注明省略了第几轮到第几轮。

### 5.5 摘要

摘要只提供背景，不承担追问依据，所以不要求结构化，由模型在几条约束里自己选可能重要的信息。

**触发**：沿用现有机制和配置。一轮正常完成后，摘要之后的已完成轮次超过 `context-summary.max-raw-turns`（默认 15）轮时，异步把最近 `keep-recent-turns`（默认 5）轮之前的那些轮并入摘要（一次最多 `max-batch-turns` 轮）。例如原文攒到 16 轮时，第 1～11 轮并入摘要，留下最近 5 轮原文。所以原文在 5 到 15 轮之间，两次摘要之间多轮上下文只追加、不改写。租约、版本号校验、失败不重试都不变。覆盖范围记在 `covered_until_turn_no`。

**输入**：旧摘要，加上要合并的轮次的卡片（5.4），去掉 SQL 和结果数据行。

**`context-summary.txt` 的要求**：

```
写一份覆盖第 1 轮到第 {end_turn} 轮的摘要，内容由你判断哪些对后续对话可能有用，例如用户关心的主题、定过的口径或纠正过的理解、重要的结论、常用的表。

- 只根据给出的内容写，不补充、不推测；
- 前后矛盾时以后面的轮次为准，被推翻的内容删掉；
- 提到具体问题时注明轮次号，例如"第 3 轮查了……"；
- 不写 SQL 和执行步骤；
- 不超过 500 字。
```

注明轮次号，是为了让模型在需要时也能用 `based_on_turn` 指向被摘要的轮次（见 6.3）。

### 5.6 前端

| 位置 | 改动 |
|---|---|
| `app/stores/chat.ts` 的 `sendMessage` | 不再保存用户消息，后端会写入。页面上的用户消息仍然立即显示 |
| `_sendGraphRequest` | 处理 `TURN_STARTED`，记下 `turnId` |
| 完成和出错时保存消息 | 请求体带上 `turnId` |
| `app/services/graph/index.ts` | 阶段三的 `GraphRequest` 增加 `forceNew`（见 6.7） |
| 历史加载 | 不变。以后可以按 `turnId` 分组显示 |

### 5.7 迁移

1. 建表和加列：MySQL 和 H2 的 schema 文件只管全新安装（`spring.sql.init.mode` 默认是 `never`）。已部署的 MySQL 用 `sql/upgrade/` 下的升级脚本，每个脚本只执行一次。阶段一的脚本是 `2026-12-28-chat-turn.sql`。
2. 旧聊天记忆迁移，由一个启动时执行、可以重复执行的任务完成：
   - 只处理在 `chat_session` 里存在、并且还没有任何轮次的会话。
   - 把聊天记忆里的消息按时间顺序配对，每一对（用户消息，助手消息）生成一个轮次：
     - 轮次字段：`turn_no` 从 1 开始，状态 COMPLETED，`question` 是用户消息，`create_time` 和 `finish_time` 分别取两条消息的时间，`thread_id` 和 `trace_id` 为空；
     - 产物：一条 PLAN 产物，payload 为 `{"legacyText": "原计划文本"}`（多轮历史按有没有 `legacyText` 区分，不另设版本号）；
   - 找不到对应会话的记忆不迁移。这类记忆来自自己生成 conversationId 的客户端。
3. 迁移完成后，代码不再读写 `spring_ai_chat_memory`。表保留一个版本，再删除。如果 `MessageWindowChatMemory` 这个 bean 没有其他使用方，一并移除。

旧会话的 `chat_message.turn_id` 保持为空。无法可靠地把旧消息对应到轮次，不做猜测。

### 5.8 阶段一验收

- 单元测试：
  - `TurnService` 的每一种状态转换，以及条件不满足时不更新；
  - 记录器的每条登记都能正确地从状态里取值；
  - 覆盖写：重试后只剩一份产物；
  - 写入新计划时清掉旧的步骤产物；
  - `buildContext` 的卡片格式，包括闲聊轮次、复用轮次的"同第 N 轮"、只有最近一轮带结果数据行、摘要落后时的省略；
  - 迁移任务可以重复执行，并且 `covered_until_turn_no` 和迁移出的轮次能对上。
- 集成测试：一次运行经历暂停、回退、审批，最后只有一个轮次，`thread_id` 是分叉后的值，产物都是最终版本。
- benchmark 准确率和改动前持平。多轮历史的内容变了，所以单轮问题也要跑一遍。

## 6. 阶段三：多轮追问

### 6.1 流程

```
INTENT_RECOGNITION → EVIDENCE_RECALL → QUERY_ENHANCE（多输出 understanding 和 follow_up）
    ├ 路线 = REUSE → TURN_REUSE_NODE（不调模型，还原依据那一轮的选表状态）→ PLANNER → …
    │                       └ 还原失败 → SCHEMA_RECALL（完整流程）
    └ 其他 → SCHEMA_RECALL → TABLE_RELATION → FEASIBILITY_ASSESSMENT → PLANNER → …（与现在一致）

SQL_GENERATE 发现复用的表不够 → SCHEMA_RECALL（兜底，每轮最多一次）
```

### 6.2 轮次索引（不进 prompt）

模型只看 5.4 的多轮上下文。能不能复用某一轮，由代码判断，所以在 `handleNewProcess` 里另外组装一份轮次索引，写进状态 key `FOLLOW_UP_TURNS`，只给代码用：

- 范围：这个会话里所有 COMPLETED 的轮次，包括已经被摘要覆盖的；
- 每项：`turnNo`、`turnId`、`reusable`，以及不能复用时的原因；
- `reusable` 的条件：有 SCHEMA 和至少一条 SQL 产物，而且 `finish_time` 在 `follow-up.max-age` 以内。

`max-age` 处理的是"那一轮的问题和口径太旧"：表结构和语义模型在复用时会重新生成（6.5），不受这个影响。以后可以改成"知识或数据源的更新时间晚于那一轮的完成时间就不复用"（第 9 节第 7 项）。

### 6.3 问题改写节点的输出

`QueryEnhanceOutputDTO`：

```json
{
  "understanding": "沿用第 2 轮的华东和月度口径，「6月以后」指 2025-07 至 2025-12",
  "canonical_query": "统计 2025 年 7 月至 12 月华东地区各月的销售额",
  "expanded_queries": ["..."],
  "follow_up": {
    "based_on_turn": 2,
    "changes": [{"type": "CHANGE_TIME", "value": "时间范围改为 2025-07 至 2025-12"}],
    "needs_new_data": false,
    "about_previous_result": false
  }
}
```

- `understanding`：100 字以内，写指代怎么消解、用了哪条业务知识、口径怎么定（5.4）。
- `follow_up`：多轮历史为"(无)"时输出 null。
- `based_on_turn`：多轮上下文里出现过的任何一轮都可以，包括摘要里注明的轮次号；与之前的轮次都无关、或拿不准时填 null。
- `changes[].type` 只能取：`ADD_FILTER`、`REMOVE_FILTER`、`CHANGE_TIME`、`ADD_COMPARE`、`CHANGE_DIMENSION`、`ADD_METRIC`、`CHANGE_METRIC`、`CHANGE_SORT_LIMIT`、`NEW_TOPIC`。
- `needs_new_data`：根据那一轮卡片里的选表和原因，判断够不够回答这个问题。

prompt 里要写清楚以下几点：

1. 撤销条件（"不看华东了"）属于 `REMOVE_FILTER`；
2. "为什么……"通常需要往下拆分，属于 `CHANGE_DIMENSION`，不属于追问结果；
3. 拿不准时，`based_on_turn` 填 null；
4. 卡片里列出的只是那一轮选中的列，同一张表的其他列没有列出，所以只有明显需要别的表时才填 `needs_new_data = true`。

`changes.type` 取了列表之外的值时，代码按 `based_on_turn = null` 处理。

### 6.4 路线规则（代码）

新建 `FollowUpRouter`，它是一个纯函数，输入 `follow_up` 和轮次索引，输出路线。结果写进状态 key `FOLLOW_UP_DECISION`，同时写入 ROUTE 产物和 `chat_turn` 的 `parent_turn_id`、`follow_up_type`。

| 规则 | 条件（按顺序匹配） | follow_up_type | 第一版怎么执行 |
|---|---|---|---|
| R-NEW | `follow_up` 为 null，或 `based_on_turn` 为 null 或不在索引里，或 `changes` 含 `NEW_TOPIC` 或非法类型 | NEW | 完整流程 |
| R-RESULT | `about_previous_result = true` | ABOUT_RESULT | 完整流程（第二版改为不重新查数） |
| R-EXTEND | `needs_new_data = true` | EXTEND | 完整流程（以后改为以那一轮的表为起点召回） |
| R-REFINE | 其余情况 | REFINE | 复用（REUSE）；依据的轮次 `reusable = false` 时走完整流程，`fallback` 记原因 |

`changes` 为空、但 `based_on_turn` 不为空时，比如"再算一遍"，也按 R-REFINE 处理。

补充：

- 请求带 `forceNew` 时按 R-NEW 处理，ROUTE 里 `userForced = true`。
- 索引为空（会话的第一轮）、也不是 `forceNew` 时，不写 `FOLLOW_UP_DECISION` 和 ROUTE，`follow_up_type` 保持为空。`follow-up.enabled = false` 时同样不写。
- `follow-up.reuse-enabled = false`（影子模式）时，R-REFINE 照常判断和记录（`follow_up_type = REFINE`），但 `executed = FULL`。上线初期可以先用影子模式统计判断的准确率。

`QueryEnhanceDispatcher` 增加一个目标：`FOLLOW_UP_DECISION.executed = REUSE` 时进入 `TURN_REUSE_NODE`，其余情况和现在一样。

### 6.5 复用：TURN_REUSE_NODE

新增节点 `TURN_REUSE_NODE`，不调模型。在 Langfuse 里能直接看出这一轮走了复用。它做三件事：

1. 读取依据的那一轮（`parent_turn_id`）的 SCHEMA、PLAN、SQL 和 QUERY 产物；
2. 按 SCHEMA 里的表名**重新生成**状态，用的是 `TableRelationNode` 里确定性的那部分逻辑（`SchemaRebuilder`）：
   - `TABLE_RELATION_OUTPUT`：按表名取回这几张表当前的表文档和列文档，用 `schemaService.buildSchemaFromDocuments` 构建。带上这几张表的**全部列**，不只是那一轮选中的列：改条件的追问常常要用同一张表的其他列；
   - 向量库按表名过滤时是分词匹配（查 `dim_region` 会连带查出 `dim_region_bak_xxx`），所以只保留名字完全一致的表文档和列文档；
   - 逻辑外键只带两端都在这几张表里的；
   - `GENEGRATED_SEMANTIC_MODEL_PROMPT`：`semanticModelService.getByAgentIdAndTableNames` 加 `buildSemanticModelPrompt`；
   - `DB_DIALECT_TYPE`：`databaseUtil.getAgentDbConfig(agentId).getDialectType()`；
3. 写入状态 key `FOLLOW_UP_BASE`（见下文）。

重新生成而不是存快照：表描述、语义模型改过以后复用到的是新内容；每轮的 SCHEMA 产物也只有几百字节。

为什么只生成这三个 key：按 `NodeIoRegistry` 的登记，被跳过的三个节点里，下游节点只会读 `TABLE_RELATION_NODE` 写的这三个 key。`TABLE_DOCUMENTS_FOR_SCHEMA_OUTPUT`、`COLUMN_DOCUMENTS__FOR_SCHEMA_OUTPUT` 只有 `TABLE_RELATION_NODE` 自己读，`FEASIBILITY_ASSESSMENT_NODE_OUTPUT` 没有下游读取方。`EVIDENCE` 在本轮已经重新召回过。

还原失败时不报错，改走完整流程。失败的情况：依据的轮次没有 SCHEMA 产物、有表取不到表文档、没有激活的数据源、重新生成时出错。
- 设置 `FOLLOW_UP_DECISION.executed = FULL` 和 `fallback = "无法还原第 N 轮的选表"`；
- 由 `TurnReuseDispatcher` 送到 `SCHEMA_RECALL_NODE`。

还原成功时：
- 记录器把这次生成的选表写成本轮的 SCHEMA 产物，`reason` 沿用依据那一轮的（规则 5：复制，不引用）；
- ROUTE 的 `reused` 记沿用了哪些产物（例如 `["SCHEMA", "PLAN", "SQL#1"]`），`skippedNodes` 记跳过的三个节点；
- 节点输出一行文字，例如"沿用第 2 轮的 2 张表（ads_trade_province_sales_monthly、dim_region），跳过表召回、选表和可行性评估。"，前端显示成"沿用上一轮"节点。

**FOLLOW_UP_BASE**：`planner.txt` 和 `new-sql-generate.txt` 各有变量 `{follow_up_base}`，放在 prompt 末尾。不是复用的轮次，这个变量为空字符串。`PromptHelper.followUpSection` 把它包成一节 `# 追问：在之前的轮次基础上修改` 和 `<follow_up_base>` 标签。内容：

```
本轮是在第 2 轮基础上的修改。
变化：改时间范围：2025-07 至 2025-12
第 2 轮的理解："只看华东"是在第 1 轮的基础上加地区条件；华东按 dim_region 的大区划分
第 2 轮的选表原因：第 1 轮的月度表没有地区字段；省份月度销售表带收货省份，经 dim_region 映射到大区
第 2 轮的计划：1. 从 ads_trade_province_sales_monthly 表关联 dim_region 表……
第 2 轮第 1 步的 SQL：SELECT …
要求：在第 2 轮的计划和 SQL 基础上修改，保留没有提到的条件和口径。
```

### 6.6 兜底：复用的表不够

1. 有 `FOLLOW_UP_BASE` 时，`SqlGenerateNode` 在它后面追加一句说明，允许模型输出 `SCHEMA_INSUFFICIENT: <缺少什么>` 代替 SQL。这句只出现在 SQL 生成的 prompt 里，不出现在规划的 prompt 里。
2. 满足以下两个条件之一就兜底：
   - 输出以 `SCHEMA_INSUFFICIENT` 开头；
   - 有 `FOLLOW_UP_BASE`，并且 SQL 生成次数已经用完。原来会进入 `END`。
3. 兜底时 `SqlGenerateNode`：
   - `SQL_GENERATE_OUTPUT` 写标记 `SCHEMA_INSUFFICIENT_MARKER`，`SqlGenerateDispatcher` 看到它就进入 `SCHEMA_RECALL_NODE`；
   - 写入 `SQL_GENERATE_SCHEMA_MISSING_ADVICE` = 缺少什么，`TableRelationNode` 选表时会读它；
   - 清空 `FOLLOW_UP_BASE`，`SQL_GENERATE_COUNT` 归零；
   - 完整流程会重新规划，所以 `PLAN_CURRENT_STEP` 重置为 1、`SQL_EXECUTE_NODE_OUTPUT` 清空；
   - `FOLLOW_UP_DECISION.executed` 改为 FULL，`fallback` 记录原因，记录器据此更新 ROUTE；
   - 输出一行文字"沿用的表不够，改为完整分析。"，之后页面上会出现表召回等节点。
4. 每轮最多兜底一次：`FOLLOW_UP_BASE` 已经清空，再出现 `SCHEMA_INSUFFICIENT` 不做特殊处理，按现有逻辑结束。

### 6.7 前端

- 复用和兜底的提示都是节点输出的文字（6.5、6.6），不新增 SSE 事件。时间线里复用节点显示为"沿用上一轮"。
- "完整重新分析"按钮：显示在消息列表末尾，条件是最后一轮的回答经过了 `TurnReuseNode`，而且之后没有回到 `SchemaRecallNode`（判断在 `app/utils/followUp.ts`）；运行中和暂停时不显示。
  - 点击后用同一个问题、带 `forceNew = true` 发起请求，创建一个新轮次，ROUTE 里记 `userForced = true`；
  - 原来那一轮保持 COMPLETED，不作废，历史里两轮都在；
  - "一轮之后紧跟着 userForced" 的情况，可以作为误判的信号做统计。

### 6.8 和暂停、回退的配合

- 复用的轮次里，`SCHEMA_RECALL`、`TABLE_RELATION`、`FEASIBILITY_ASSESSMENT` 没有执行，所以不会出现在回退候选里。
- `TURN_REUSE_NODE` 不读 `USER_STEERING`，所以也不在候选里。
- 用户在复用的轮次里暂停并提示"应该用退款表"时，回退路由可以选 `QUERY_ENHANCE_NODE`。它会带着提示重新判断路线，需要时改走完整流程。
- 恢复、回退都不改变轮次，产物照常覆盖写（规则 2、3）。

### 6.9 阶段三验收

- 单元测试：
  - `FollowUpRouter` 的每条规则，以及非法输出、依据的轮次不在索引里或不能复用时的处理；
  - `TURN_REUSE_NODE` 还原状态，以及还原失败时降级；
  - `SqlGenerateDispatcher` 的兜底条件和"每轮最多一次"；
  - 各状态 key 在 `NodeIoRegistry` 里的登记。
- 图测试：
  - 复用路线确实跳过了三个节点，下游节点拿到的状态和完整流程一致；
  - 兜底路线能回到 `SCHEMA_RECALL_NODE`，并且 `TableRelationNode` 能读到缺少什么。
- 多轮评测集（做法见 12-23 讨论稿第 7 节）：
  - 每个追问标注期望的 `based_on_turn`、`changes` 和路线；
  - 分别统计 `changes` 的准确率、路线的准确率、兜底触发率和最终答案的准确率；
  - 再比较复用轮次和完整流程的耗时、费用，数据从 Langfuse 取。
- 验收线：
  - 追问轮次的最终答案准确率不低于每轮都走完整流程；
  - 复用轮次的平均耗时明显低于完整流程，具体数字在评测集建好后定。

## 7. 配置

前缀 `spring.ai.alibaba.data-agent`：

| 配置 | 默认值 | 说明 |
|---|---|---|
| `turn.result-max-rows` | 20 | RESULT 产物最多保存几行 |
| `context-summary.max-raw-turns` | 15 | 原文最多几轮；超过时触发摘要 |
| `context-summary.keep-recent-turns` | 5 | 摘要后保留几轮原文 |
| `context-summary.max-batch-turns` | 20 | 一次摘要最多合并几轮 |
| `follow-up.enabled` | true | 阶段三的开关。关闭后不判断路线，所有问题都走完整流程 |
| `follow-up.reuse-enabled` | true | 关闭后是影子模式：照常判断和记录路线，但 R-REFINE 也走完整流程 |
| `follow-up.max-age` | 24h | 完成时间超过这个时长的轮次不能复用 |

`context-summary` 的其他配置（开关、租约时长、模型超时）沿用现有的。原来的 `turn.context-sql-turns`、`follow-up.candidate-turns` 删除。

## 8. 新增的状态 key 和节点

| 名称 | 类型 | 写入方 | 读取方 |
|---|---|---|---|
| `TURN_ID` | 状态 key | `handleNewProcess` | 产物记录器 |
| `FOLLOW_UP_TURNS` | 状态 key | `handleNewProcess`：会话里已完成轮次的索引（6.2），不进 prompt | `QUERY_ENHANCE_NODE` |
| `FOLLOW_UP_FORCED` | 状态 key | `handleNewProcess`（请求的 `forceNew`） | `QUERY_ENHANCE_NODE` |
| `FOLLOW_UP_DECISION` | 状态 key | `QUERY_ENHANCE_NODE`；`TURN_REUSE_NODE` 和兜底时会更新 | `QueryEnhanceDispatcher`、`TurnReuseDispatcher`、`SqlGenerateDispatcher` |
| `FOLLOW_UP_BASE` | 状态 key | `TURN_REUSE_NODE`；兜底时清空 | `PLANNER_NODE`、`SQL_GENERATE_NODE` |
| `SCHEMA_INSUFFICIENT_MARKER` | `SQL_GENERATE_OUTPUT` 的取值 | `SQL_GENERATE_NODE` 兜底时 | `SqlGenerateDispatcher`、产物记录器 |
| `TURN_REUSE_NODE` | 节点 | — | — |

所有 key 都用 `KeyStrategy.REPLACE`，并在 `NodeIoRegistry` 里登记，这样 Langfuse 的节点输入输出里能看到它们。

## 9. 实现前确认

写本文时以下几项没有逐一核对代码。实现前先确认，有出入就更新本文：

1. ~~图生命周期监听器的接口~~（已确认：`GraphLifecycleListener` 的方法都有默认实现；`after()` 拿到的状态已包含本节点写入的值；`CompileConfig.Builder.withLifecycleListener` 往队列里追加，可以注册多个）。
2. ~~SQL 产物的步骤号从哪里取~~（已确认：`before()` 记下执行前的 `PLAN_CURRENT_STEP`，见 5.3）。
3. ~~`TABLE_RELATION_OUTPUT` 能否原样序列化~~（不再需要：SCHEMA 只存表名和列名，复用时重新生成，见 6.5）。`TABLE_RELATION_OUTPUT` 从 checkpoint 恢复后可能是 `Map`，记录器用 Jackson `convertValue` 处理。
4. ~~已部署的环境怎么加表、加列~~（阶段一已确认：用 `sql/upgrade/` 下只执行一次的升级脚本，见 5.7）。覆盖写不用 `MERGE`，见 5.3。
5. ~~会话标题生成的触发方式~~（阶段一已确认：后端在 `turn_no = 1` 时调用 `SessionTitleService.scheduleTitleGeneration`；它自己会跳过已有自定义标题的会话）。
6. 闲聊和判断为无法回答时，`FINAL_ANSWER` 由哪个节点写入，记录器能否在那个节点执行完时读到。
7. 有没有可用的"知识或数据源更新时间"，用来替代 6.2 里的 `max-age`。
8. Spring AI JDBC 聊天记忆的表名和列名，以及除了 `MultiTurnContextManager`、`ContextSummaryService`、`MessageWindowChatMemory` 这个 bean 之外，还有没有别的地方在读写它。
9. ~~复用时怎么按表名取回这几张表的表文档和列文档（6.5）~~（已确认：`SchemaService.getTableDocuments` 和 `getColumnDocumentsByTableName`，见 `SchemaRebuilder`）。

## 10. 默认决定

| 编号 | 问题 | 做法 |
|---|---|---|
| D1 | 在哪里判断追问 | 问题改写节点多输出 `follow_up`，不新增调用模型的节点。如果评测发现它的 prompt 太重、影响了改写质量，再拆成单独的节点，`follow_up` 的格式不变 |
| D2 | 路线由谁决定 | 代码规则（`FollowUpRouter`），模型只负责描述变化 |
| D3 | 第一版执行哪些路线 | 只执行 NEW 和 REFINE。EXTEND、ABOUT_RESULT 会识别并记录，但按完整流程执行 |
| D4 | 产物怎么存 | payload 存 JSON，结构由 kind 和版本号决定。出现查询需求后再加列 |
| D5 | 结果存多少 | 最多 20 行，可以配置。多轮历史只给最近一轮带前几行（500 字以内） |
| D6 | 旧会话的记忆 | 迁移成轮次和 legacy 格式的 PLAN 产物 |
| D7 | 用户消息谁来写 | 后端，在创建轮次的同一个事务里写入 |
| D8 | 新问题到来时还有没结束的轮次 | 结束上一轮，状态改为 CANCELLED（处理方式见 5.1） |
| D9 | 完整重新分析 | 创建新轮次，带 `forceNew`，ROUTE 里记 `userForced` |
| D10 | 复用时产物怎么处理 | 复制到本轮，不引用别的轮次 |
| D11 | 模型能看到哪些轮次 | 两层：摘要 + 最近几轮原文（原文 `keep-recent-turns`～`max-raw-turns` 轮，默认 5～15）。追问可以依据其中任何一轮，能不能复用由代码按轮次索引判断 |
| D12 | 兜底次数 | 每轮最多一次 |
| D13 | 快照过期 | 第一版按 `max-age`（默认 24 小时）判断 |
| D14 | 原文卡片写什么 | 问、理解、口径、选表、原因、思路、SQL、结果、回复（5.4）。不写逐条计划步骤和分析框架 |
| D15 | 哪些节点输出"理解" | 问题改写（`understanding`）、选表（`reason`）、规划（已有的 `thought_process`） |
| D16 | 摘要写什么 | 不要求结构化，由模型在几条约束里自己选，500 字以内 |
