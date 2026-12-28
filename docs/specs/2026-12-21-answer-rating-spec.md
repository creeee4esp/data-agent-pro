# Spec：回答评分（1～5 星）并同步到 Langfuse

- 日期：2026-12-21，2026-12-28 按问答轮次重写
- 状态：待实现
- 读者：负责实现的开发者
- 相关文档：[问答轮次与多轮追问](2026-12-28-chat-turn-follow-up-spec.md)（本文依赖其中的 `chat_turn`）。本文替代 [问答轮次与评分讨论稿](2026-12-28-chat-turn-and-feedback-discussion.md) 第 4、5 节

## 1. 目标

用户可以给每一轮问答的回答打 1～5 星。评分挂在**问答轮次**（`chat_turn`）上，存进 MySQL，同时写到 Langfuse，挂在这一轮最终那段执行的 trace 上，在 Langfuse 里能按分数筛选和统计。

## 2. 需求

| 编号 | 需求 |
|---|---|
| R1 | 会话里最新一轮正常完成后，在它的回答下方显示 1～5 星打分框，带关闭按钮 |
| R2 | 只能给会话里**最新的、已完成**的一轮打分。用户发出新问题之后，旧的一轮不能再打分或改分 |
| R3 | 能改分。打分后打分框收起，只显示已选的星级；点击可以展开重新打分 |
| R4 | 刷新页面、切换会话回来后，最新一轮仍然可以打分，已打的分照常显示 |
| R5 | 关闭打分框或不打分：不产生任何记录 |
| R6 | 评分在 Langfuse 里可见，能按分数筛选（比如只看 1～2 星的 trace） |
| R7 | MySQL 是权威数据源，Langfuse 里的是分析用副本。Langfuse 关闭或同步失败时，评分照常保存 |
| R8 | 评分**不进多轮上下文**：模型暂时看不到之前回答的评分 |

"正常完成"指轮次状态是 COMPLETED（见轮次 spec 5.1）。出错、取消、过期、暂停中、等待审批的轮次都不能打分。暂停、审批、回退都属于同一轮，最终正常完成后才能打分。

## 3. 数据模型

### 3.1 chat_feedback

```sql
CREATE TABLE IF NOT EXISTS chat_feedback (
  id BIGINT NOT NULL AUTO_INCREMENT,
  turn_id VARCHAR(36) NOT NULL COMMENT '轮次ID（chat_turn.id）',
  trace_id VARCHAR(32) DEFAULT NULL COMMENT '这一轮最终那段执行的 Langfuse trace，从 chat_turn.trace_id 复制；Langfuse 关闭时为空',
  score TINYINT NOT NULL COMMENT '1～5 星',
  version INT NOT NULL DEFAULT 1 COMMENT '每次改分加 1，用于判断同步的是不是最新的分',
  langfuse_synced TINYINT NOT NULL DEFAULT 0 COMMENT '当前版本是否已写入 Langfuse：0 否，1 是',
  create_time DATETIME(3) NOT NULL COMMENT '首次打分时间，由 Java 传入',
  update_time DATETIME(3) NOT NULL COMMENT '最后改分时间，由 Java 传入',
  PRIMARY KEY (id),
  UNIQUE KEY uk_feedback_turn (turn_id),
  KEY idx_feedback_score (score),
  KEY idx_feedback_update_time (update_time),
  CONSTRAINT fk_feedback_turn FOREIGN KEY (turn_id) REFERENCES chat_turn (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '用户对一轮回答的评分';
```

- 一轮最多一条评分（当前是单用户会话）。不打分没有记录。
- 会话、智能体、问题都通过 `turn_id` 关联 `chat_turn` 查询，不冗余存储。
- `trace_id` 由后端从 `chat_turn.trace_id` 复制，不接受客户端传入。
- 时间列不设数据库默认值，由 Java 传入，和 `chat_turn` 等表的约定一致。实际建表语句以 `schema.sql`、`schema-h2.sql`（H2 用 `TIMESTAMP(3)`，不写 COMMENT）和升级脚本为准。
- 已部署的 MySQL 用升级脚本 `sql/upgrade/2026-12-28-chat-feedback.sql`，在 `2026-12-28-chat-turn.sql` 之后执行一次。

### 3.2 评分不是轮次产物

评分不写进 `chat_turn_artifact`，`TurnHistory`、`MultiTurnContextManager`、`ContextSummaryService` 都不读 `chat_feedback`。所以多轮历史的卡片和摘要里都没有评分（R8）。以后要让模型参考评分时，再单独设计。

## 4. 后端

### 4.1 接口

放进现有的 `ChatController`（`/api`）。

**打分或改分**：`POST /api/sessions/{sessionId}/turns/{turnId}/feedback`，请求体 `{"score": 4}`

| 状态码 | 含义 |
|---|---|
| 200 | 保存成功，返回 `{"turnId", "score"}` |
| 400 | score 不是 1～5 的整数 |
| 404 | 轮次不存在，或者不属于这个会话 |
| 409 | 不是会话里最新的一轮，或者这一轮不是 COMPLETED |
| 500 | 写库失败 |

**查询最新一轮的评分状态**：`GET /api/sessions/{sessionId}/feedback/latest`

返回 `{"turnId": "...", "ratable": true, "score": 4}`。最新一轮不能打分时 `ratable = false`，没打分时 `score = null`，会话里还没有轮次时 `turnId = null`。

### 4.2 打分的判断和写入（`FeedbackService.rate`）

在一个事务里：

1. 校验 score ∈ [1, 5]，否则 400。
2. 锁住会话行（`ChatTurnMapper.lockSession`，和创建轮次用同一把锁，所以"新问题刚发出、旧回答在改分"不会交错）。
3. 查轮次：不存在或 `session_id` 不对，404。
4. 查会话里 `turn_no` 最大的轮次（不过滤状态）：不是这一轮，或者这一轮不是 COMPLETED，409。
   - 不能先过滤已完成的轮次再取最大：新问题正在运行、或者已经失败时，旧回答会重新变得能打分。
5. 覆盖写，沿用产物表的写法（MySQL 和 H2 一套）：先 `UPDATE … SET score, version = version + 1, langfuse_synced = 0, update_time`；影响 0 行再 `INSERT`（version = 1）；`INSERT` 撞上唯一约束时再 `UPDATE` 一次。`trace_id` 每次都从轮次复制。

事务提交后，把这一轮交给 Langfuse 同步（4.3），不等结果，直接返回 200。

**查询**（`FeedbackService.latest`）：取会话里 `turn_no` 最大的轮次；它是 COMPLETED 时 `ratable = true`，再带上已有的评分。

### 4.3 同步到 Langfuse

- 用一个**单线程**的执行器，按提交顺序串行同步，避免旧请求晚到覆盖新分。
- 同步任务执行时重新读这一轮的评分（拿到最新的 score 和 version），而不是用提交时的值。
- 跳过的情况：Langfuse 关闭（`OpenTelemetryConfig.enabled = false`）、`trace_id` 为空。这时 `langfuse_synced` 保持 0。
- 写入：`POST {host}/api/public/scores`，Basic 认证（public-key:secret-key，复用 `OpenTelemetryConfig`），请求体：

  ```json
  {"id": "user_rating-<turnId>", "traceId": "<trace_id>", "name": "user_rating",
   "value": 4, "dataType": "NUMERIC", "configId": "<user_rating 的 score config id，有就带上>"}
  ```

  score `id` 按轮次固定，改分时覆盖同一条。超时 5 秒。
- 成功后 `UPDATE chat_feedback SET langfuse_synced = 1 WHERE turn_id = ? AND version = ?`：期间又改了分，版本对不上就不标，下一个同步任务会处理。
- 失败只记 warn 日志，日志里不打印 key。补发脚本不在本期范围。

**实现前要先验证**：Langfuse 对同一个 score `id` 的重复写入是不是覆盖（R3 依赖这一点）。在开发用的 Langfuse 上用 curl 写两次同一个 id、不同的 value，看网页或 ClickHouse 的 `scores` 表。如果不是覆盖，先告诉用户再决定做法。

### 4.4 Langfuse 一侧

- 用接口 `POST /api/public/score-configs` 建 `user_rating`：类型 NUMERIC，范围 1～5。建之前先查有没有同名的，避免重复。拿到的 config id 写进配置 `spring.ai.alibaba.data-agent.feedback.langfuse-score-config-id`（可以为空，为空时请求体不带 `configId`）。
- 在 `docs/LANGFUSE_GUIDE.md` 补一节：在哪里看评分，怎么按 `user_rating` 筛选 trace，怎么和追问路线的 tag（`route:REUSE` 等）一起筛选。

## 5. 前端（`data-agent-frontend-nuxt`）

新建 `app/components/chat/ChatRatingBar.vue`，显示在消息列表末尾、最新一轮回答的下方。

**什么时候显示**

- 进入会话、或者一次运行正常结束后，调用 `GET /feedback/latest`；`ratable = true` 时显示。
- 运行中、暂停中、等待审批时不显示。
- 发出新问题时立即隐藏（新一轮开始后，旧的一轮已经不能打分）。

**三种状态**

| 状态 | 显示 | 操作 |
|---|---|---|
| 未打分 | "这次回答怎么样？" + 5 颗星 + 关闭按钮 | 点星提交；点关闭隐藏，不发请求 |
| 已打分（收起） | "已评分" + 已选的星级（只读）+ "修改" | 点"修改"展开 |
| 展开改分 | 5 颗星，当前星级高亮 + "取消" | 点星提交，成功后收起；点"取消"收起，不改分 |

- 关闭只对当前页面有效。刷新或切换会话回来，最新一轮没打分的话，打分框会再出现（R4）。
- 提交返回 409 时，直接隐藏打分框，不报错；其他错误给一个轻提示，保持当前状态。
- 状态放在 `app/stores/chat.ts` 的会话状态里（`{turnId, ratable, score, collapsed, dismissed}`），不持久化。
- 请求封装放在 `app/services/chat/index.ts`。

UI 风格跟随现有组件（Vuetify），文案用中文。

## 6. 测试

| 层级 | 必须覆盖 |
|---|---|
| `FeedbackService`（单元测试） | score 越界 400；轮次不属于会话 404；不是最新一轮、最新一轮不是 COMPLETED（RUNNING、FAILED、WAITING_REVIEW）409；首次写入；改分后 version + 1、`langfuse_synced` 重置为 0；提交后交给同步 |
| 同步 | Langfuse 关闭或 `trace_id` 为空时不调用客户端；成功后按 version 标记已同步；版本已变时不标；失败时不抛出、不标记；同步时读的是最新的分 |
| Langfuse 客户端 | 请求路径、Basic 认证头、请求体字段（用 JDK `HttpServer` 做本地 mock） |
| Mapper（H2 集成测试） | 建表、首次写入、覆盖写、按轮次查、按 version 标记同步、删除轮次时级联删除 |
| 查询接口 | 没有轮次、最新一轮不可打分、可打分未打分、已打分四种返回 |
| 多轮上下文 | `buildContext` 的输出里不出现评分 |
| 前端（vitest） | 打分框的显示条件和三种状态的切换（抽成 `app/utils/` 里的纯函数测） |

## 7. 验收

1. 全量后端测试通过（包括 checkstyle），前端 `npm.cmd run test:unit` 通过。
2. 本地联调：
   - 问一个问题，回答结束后出现打分框；打 4 星后打分框收起、显示 4 星；MySQL `chat_feedback` 有一行，`langfuse_synced = 1`；Langfuse 里这条 trace 上有 `user_rating = 4`；
   - 展开改成 2 星：MySQL 是 2 星、`version = 2`；Langfuse 里还是一条评分，值为 2；
   - 刷新页面：仍显示已评 2 星，可以再改；
   - 再问一个问题：上一轮的打分框消失；直接调接口给上一轮打分返回 409；
   - 点关闭不打分：MySQL 和 Langfuse 都没有记录；刷新后打分框再次出现；
   - 关掉 Langfuse（`enabled = false`）后打分：MySQL 有记录，`langfuse_synced = 0`，接口正常返回；
   - 打过分的轮次，下一轮的多轮历史（Langfuse 里问题改写节点的输入）里没有评分。

## 8. 约束

- 改数据库（执行升级脚本）、在 Langfuse 里建 score config 之前，先告诉用户。
- Langfuse 的 key 只在被忽略的本地配置里，不要写进会提交的文件。
- 不要改 `application.yml` 和 `application-local.yml` 里与这次无关的配置。

## 9. 不在本期范围

- 点赞点踩、评论、原因标签。
- 补发 `langfuse_synced = 0` 的评分。表结构已经留了字段。
- 让模型参考之前回答的评分（R8）。
- 多用户各自评分（需要把唯一键改成轮次 + 用户）。
