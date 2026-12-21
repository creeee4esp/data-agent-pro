# Spec：回答评分（1～5 星）并同步到 Langfuse

- 日期：2026-12-21
- 读者：负责实现的 AI 编程助手

## 1. 目标

每次回答**正常结束**后，前端在这条回答下面显示一个 1～5 星的打分框。用户可以打分，也可以关掉不打。评分存进 MySQL，同时写到 Langfuse，挂在这次回答的 trace 上，在 Langfuse 里能按分数筛选和统计。

## 2. 需求（用户已确认）

| 编号 | 需求 |
|---|---|
| R1 | 回答正常结束后，在**最新一条**回答下方显示 1～5 星打分框，带关闭按钮 |
| R2 | 只能给最新一次回答打分。用户发出新问题、关闭打分框、刷新页面或切换会话之后，旧回答的打分框不再显示，也不再记录 |
| R3 | 关闭打分框或不打分：不产生任何记录 |
| R4 | 评分在 Langfuse 里可见，能按分数筛选（比如只看 1～2 星的 trace） |
| R5 | MySQL 是权威数据源，Langfuse 里的是分析用副本。两边用 `trace_id` 关联，MySQL **不存**完整 trace |

"正常结束"指图执行完成并发出 `complete` 事件，不代表回答一定正确。以下情况**不显示**打分框：出错（`error` 事件）、用户取消或断开连接、停下来等待人工审核。人工审核之后恢复执行并正常结束的那一段，可以打分，评分挂在恢复那一段的 trace 上（`graph-feedback`）。

## 3. 默认决定（用户还没确认；实现前先问，用户没意见就按这里做）

| 编号 | 问题 | 默认做法 |
|---|---|---|
| D1 | 打完分能不能改 | 能。同一条回答再提交一次就覆盖，MySQL 按 `trace_id` 更新，Langfuse 用固定的 score id 覆盖。界面上打分后显示已选的星级，可以重新选 |
| D2 | 要不要附带评论 | 不要，只有星星 |
| D3 | Langfuse 关闭时 | 不显示打分框。这时没有 trace，traceId 为空，评分无法和 Langfuse 关联（见 4.4） |
| D4 | 关联到 `chat_message` | 本期先不做，`message_id` 列允许为空，不回填 |

## 4. 设计

### 4.1 数据流

```
图执行正常结束（GraphServiceImpl.handleStreamComplete，不在等待人工审核）
  → SSE complete 事件里带上本次根 span 的 traceId
  → 后端记录：conversation（会话）的"最新可评分 traceId"
前端收到 complete 事件 → 在最新一条回答下面显示打分框（记住 traceId）
用户点了 N 星 → POST /api/feedback {sessionId, traceId, score}
后端：
  1. 校验 score ∈ [1,5]
  2. 校验 traceId 是这个会话当前"最新可评分 traceId"，否则返回 409
  3. 写 MySQL chat_feedback（按 trace_id upsert）        ← 必须成功，失败返回 500
  4. 写 Langfuse score（name=user_rating，NUMERIC，value=N）← 尽力而为，失败只记 warn 日志
  5. 写成功后把 langfuse_synced 置为 1
```

### 4.2 MySQL 表

在 `data-agent-management/src/main/resources/sql/schema.sql` 末尾追加。同时在 `sql/h2/schema-h2.sql` 里加一份 H2 兼容的版本：H2 不支持 `ON UPDATE CURRENT_TIMESTAMP` 和表、列上的 `COMMENT`，参考这个文件里其他表的写法。

```sql
CREATE TABLE IF NOT EXISTS chat_feedback (
  id                 BIGINT      NOT NULL AUTO_INCREMENT,
  session_id         VARCHAR(36) NOT NULL COMMENT '会话 ID（chat_session.id）',
  agent_id           INT         NOT NULL COMMENT '智能体 ID，冗余存一份，方便按智能体统计',
  message_id         BIGINT               COMMENT '被打分的回答（chat_message.id），本期不回填',
  trace_id           VARCHAR(32) NOT NULL COMMENT 'Langfuse trace ID（32 位十六进制）',
  score              TINYINT     NOT NULL COMMENT '1～5 星',
  langfuse_synced    TINYINT     NOT NULL DEFAULT 0 COMMENT '是否已写入 Langfuse：0 否，1 是',
  create_time        TIMESTAMP   DEFAULT CURRENT_TIMESTAMP COMMENT '首次打分时间',
  update_time        TIMESTAMP   DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最后修改时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_trace_id (trace_id),
  INDEX idx_session_id (session_id),
  INDEX idx_agent_score (agent_id, score),
  INDEX idx_create_time (create_time),
  FOREIGN KEY (session_id) REFERENCES chat_session(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '用户对回答的评分';
```

已有的元数据库（默认 `saa_data_agent`）要手动执行一次建表语句（`spring.sql.init.mode` 默认是 `never`）。执行前先告诉需求方。

### 4.3 后端改动

| 位置 | 改动 |
|---|---|
| `vo/GraphNodeResponse.java` | 加字段 `traceId`（可空）；`complete(agentId, threadId)` 加一个带 traceId 的重载，或者改成 builder |
| `service/graph/GraphServiceImpl.java` `handleStreamComplete` | 不在等待人工审核时：从 `context.getSpan()` 取 `getSpanContext().getTraceId()`（span 有效时才取；Langfuse 关闭时 span 无效，traceId 为空），放进 complete 事件，并登记为这个会话的"最新可评分 traceId"。等待人工审核、出错、取消时，**清除**这个会话的最新可评分 traceId |
| 新：`service/feedback/` 下的服务 | "最新可评分 traceId"的登记和查询：按 conversationId 存在内存的 `ConcurrentHashMap` 里，只需要单实例，重启后丢失可以接受，这时旧回答不能再打分，符合 R2；评分的校验、写库、写 Langfuse |
| 新：`entity/ChatFeedback`、`mapper/ChatFeedbackMapper` | 照现有 MyBatis 写法（参考 `ChatMessage`、`ChatContextSummaryMapper`）。upsert 用 `INSERT ... ON DUPLICATE KEY UPDATE score = VALUES(score), langfuse_synced = 0`；H2 测试用的写法要能在 H2 的 MySQL 模式下运行，不行就先查后插或更新 |
| 新：`controller` 里的接口 | `POST /api/feedback`，请求 `{sessionId, traceId, score}`，可以放进现有的 `ChatController`（`@RequestMapping("/api")`）。返回：200（含 score）/ 400（参数错误）/ 409（不是最新的可评分回答）/ 500（写库失败） |
| Langfuse 写入 | 新建一个小客户端：`POST {host}/api/public/scores`，Basic 认证（public-key:secret-key，复用 `OpenTelemetryConfig` 里的配置），请求体 `{"id": "<traceId>-user_rating", "traceId": "...", "name": "user_rating", "value": N, "dataType": "NUMERIC"}`。`langfuse.enabled=false` 时跳过。超时 5 秒；失败只记 warn，日志里不打印 key |
| `agent_id` 的来源 | 用 `chat_session.agent_id`，按 sessionId 查 |

**要先验证的一点**：Langfuse 对同一个 score `id` 的重复写入是不是覆盖（D1 依赖这一点）。先在开发用的 Langfuse 上用 curl 写两次同一个 id、不同的 value，查 ClickHouse 的 `scores` 表或者看网页确认。如果不是覆盖，告诉用户，再决定是改成"不能改分"，还是接受 Langfuse 里有多条。

### 4.4 前端改动（`data-agent-frontend-nuxt`）

| 位置 | 改动 |
|---|---|
| `app/services/graph/index.ts` | `complete` 事件现在没有读取数据：改成解析 `event.data`，拿到 `traceId`，交给 `onComplete` 回调 |
| `app/stores/chat.ts` | 每个会话只保存一个"待评分"状态 `{traceId, messageKey}`，不持久化。收到带 traceId 的 complete 事件时设置；发出新问题、关闭、提交成功（D1 允许改分，提交后可以保留状态显示已选星级）、切换会话时清除 |
| `app/components/chat/ChatMessageList.vue`（或者新建 `ChatRatingBar.vue`） | 只在"待评分"那条回答下面渲染 5 颗星和关闭按钮；提交时调用 `POST /api/feedback`；409 时直接隐藏打分框，不报错；其他错误给一个轻提示 |
| traceId 为空（Langfuse 关闭） | 按 D3 **不显示**打分框。在实现总结里告诉用户：要在 Langfuse 关闭时也能打分，得另外给每次回答生成一个 id |

UI 风格跟随现有组件（Vuetify）。文案用中文，比如"这次回答怎么样？"。

### 4.5 Langfuse 一侧

- 在 Settings → Scores Configs 里新建 `user_rating`：类型 NUMERIC，范围 1～5。这一步可以用 Langfuse 接口完成（`/api/public/score-configs`），也可以写进 `docs/LANGFUSE_GUIDE.md` 让用户手动配置。做之前先问用户。
- 在 `docs/LANGFUSE_GUIDE.md` 补一节：在哪里看评分、怎么按 `user_rating` 筛选 trace、看板里怎么加"平均分趋势"。

## 5. 测试要求

用户要求测试先行：先写测试，再写实现，最后全量测试必须通过。

| 层级 | 必须覆盖 |
|---|---|
| 评分服务（单元测试） | score 越界返回 400；traceId 不是最新的返回 409；正常写库；同一 traceId 再写是更新不是新增；Langfuse 失败时仍返回成功，`langfuse_synced=0`；Langfuse 关闭时不调用客户端 |
| 最新可评分 traceId 的登记 | 正常结束时登记；等待人工审核、出错、取消时清除；新的一次正常结束会覆盖旧的；不同会话互不影响 |
| `GraphServiceImpl` | 正常结束的 complete 事件里带 traceId；Langfuse 关闭时 traceId 为空，不报错 |
| Langfuse 客户端 | 请求路径、Basic 认证头、请求体字段正确（用本地 HTTP mock，比如 JDK `HttpServer` 或 `MockRestServiceServer`，参考现有测试的写法） |
| Mapper（集成测试） | 在 H2 上建表、upsert、按 trace_id 查（参考 `ChatContextSummaryMapperIntegrationTest`） |
| 前端 | 项目里有 vitest 的话，给 store 的状态切换写单元测试；没有的话，在总结里写清楚手动验证的步骤 |

## 6. 验收

1. 全量后端测试通过：`.\mvnw.cmd -B -pl data-agent-management test "-Djacoco.skip=true"`（包括 checkstyle）。
2. 启动后端和前端，问一个问题：
   - 回答结束后出现打分框；打 4 星后，MySQL `chat_feedback` 里有一行，`langfuse_synced=1`；
   - Langfuse 里这条 trace 上有 `user_rating = 4`，在 Tracing 里按 `user_rating` 筛选能找到它；
   - 再问一个问题，上一条回答的打分框消失；直接调接口给上一条打分返回 409；
   - 点关闭不打分：MySQL 和 Langfuse 都没有记录。
3. 用 ClickHouse 核对 Langfuse 里的评分（`scores` 表），方法参考 `docs/LANGFUSE_GUIDE.md` 第 8 节。

## 7. 约束

- 代码风格：Java 8 语法（项目用 JDK 17 编译，但新代码按 Java 8 写法）；中文注释和 Javadoc；license 头、日志和异常信息用英文；显式 import，不用通配符；测试前运行 `.\mvnw.cmd -B -q -pl data-agent-management spring-javaformat:apply`，之后用 `git restore` 还原它顺带改动的 `KnowledgeRetrievalBenchmarkIT.java`；checkstyle 不允许未使用的 import，文件末尾要有换行。
- 不要改 `application.yml` 和 `application-local.yml` 里与这次无关的配置；Langfuse 的 key 只在被忽略的 `data-agent-management/config/application-local.yml` 里，不要写进会提交的文件。
- 提交：只 add 这次改动的具体路径，按“后端 / 前端 / 文档”分开提交；推送前先告诉需求方。不要 force push。
- 不要停掉开发环境里正在运行的服务（后端、MySQL、Elasticsearch、Langfuse 等）。
- 改数据库（执行建表语句）、在 Langfuse 里建 score config 之前，先告诉用户并得到同意。

## 8. 不在本期范围

- 点赞点踩、评论、原因标签（D2）。
- 把评分关联到 `chat_message`（D4）。
- 补发脚本：把 `langfuse_synced=0` 的评分重新推到 Langfuse。表结构已经留了字段，脚本以后再做。
- 人工审核前后两段 trace 的关联。
- 多实例部署时"最新可评分 traceId"的共享存储（本期存在内存里）。
