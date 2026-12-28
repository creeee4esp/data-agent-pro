# 讨论稿：用问答轮次关联回答评分、执行记录与多轮分析

- 日期：2026-12-28
- 状态：设计建议。`chat_turn` 已按[问答轮次 spec](2026-12-28-chat-turn-follow-up-spec.md) 实现；第 4、5 节的评分设计已被[回答评分 spec](2026-12-21-answer-rating-spec.md) 替代，以那份为准。
- 相关文档：[回答评分](2026-12-21-answer-rating-spec.md) · [暂停与引导](2026-12-22-run-pause-steer-spec.md) · [节点回退](2026-12-22-rewind-router-spec.md) · [多轮追问](2026-12-23-follow-up-turns-discussion.md)

## 1. 为什么需要一轮问答的标识

建议引入 `chat_turn`。用户提出一个新问题时，后端生成一次 `turnId`。暂停补充、审批、节点回退和自动修复沿用这个 ID。用户在回答完成后提出追问，才创建下一轮。

例如，用户要求分析 2025 年的销售情况，中途补充“扣除退款”，审批计划后拿到报告并打了 4 星。

| 事件 | 轮次 | 图执行标识 | Langfuse 追踪 | 可否评分 |
|---|---|---|---|---|
| 首次执行，用户暂停 | T1 | G1 | A · graph-stream | 否 |
| 恢复时回退到选表之前，随后等待审批 | T1 | G2 | B · graph-resume | 否 |
| 审批通过，完成分析 | T1 | G2 | C · graph-feedback | 是，4 星属于 T1，同步到 C |
| 用户追问“只看华东” | T2 | G3 | D · graph-stream | T1 不再接受改分，已有 4 星保留 |

同一轮可以产生多条展示消息、多个图执行标识和多段追踪。只用会话 ID 会把不同回答混在一起，只用最后一条消息 ID 又容易选中回退通知或单独的文本回复。用轮次关联评分后，仍能通过最终 Trace 定位用户实际评价的那段执行。

## 2. 表之间的关系

```mermaid
flowchart TD
    A[agent] -->|1 对多| S[chat_session]
    S -->|1 对多| T[chat_turn]
    T -->|1 对多| M[chat_message]
    T -->|0 或 1 条| F[chat_feedback]
    T -.->|后续按需保存| P[chat_turn_snapshot]
    S -.->|conversation_id| H[spring_ai_chat_memory]
    S -.->|conversation_id| C[chat_context_summary]
    T -.->|当前执行标识| G[graph_thread]
    G -->|1 对多| K[graph_checkpoint]
    F -.->|最终 trace_id| L[Langfuse user_rating]
```

实线表示现有或建议建立的主外键关联，虚线表示逻辑关联或后续扩展。保留现有 `chat_message.session_id`，方便加载整个会话和兼容历史消息。框架管理的记忆表与图执行表不改结构。

| 表 | 负责什么 | 处理建议 |
|---|---|---|
| `chat_session` | 会话归属、标题、置顶和删除 | 保留，作为轮次排序和并发控制的入口 |
| `chat_turn` | 一轮问答的状态、顺序、执行与追问关系 | 新增，作为评分和分析复用的关联对象 |
| `chat_message` | 用户原文、时间线、报告、提示和错误 | 新增可空的 `turn_id`，同轮消息共享该 ID |
| `spring_ai_chat_memory` | 模型下一轮需要的语义记忆 | 保留，后续从本轮实际口径和结果生成，避免只记执行计划 |
| `chat_context_summary` | 早期多轮对话的滚动摘要 | 保留，按会话维护 |
| `chat_turn_snapshot` | 可复用的 Schema、成功执行的 SQL、结果引用 | 多轮复用阶段再建，按 `turn_id` 关联 |
| `chat_feedback` | 已提交的星级及同步状态 | 新增，未打分时无记录 |
| `graph_thread`、`graph_checkpoint` | 图执行、暂停恢复与历史回退 | 保留，由框架管理，单独制定释放后清理策略 |

当前 MySQL Saver 将业务 `threadId` 存入 `graph_thread.thread_name`，内部主键 `thread_id` 用于关联 Checkpoint。不要将业务执行标识直接外键关联到该主键。释放线程也不等于物理删除快照。

## 3. chat_turn 设计

| 字段 | MySQL 类型 | 约束与含义 |
|---|---|---|
| id | VARCHAR(36) | 主键，后端生成的 UUID |
| session_id | VARCHAR(36) | 非空，关联 chat_session.id |
| turn_no | INT | 会话内单调递增，与 session_id 组合唯一 |
| status | VARCHAR(32) | 非空，见下方状态图 |
| current_thread_id | VARCHAR(36) | 当前业务执行标识，回退分叉成功后更新 |
| final_trace_id | VARCHAR(32) | 可空，仅在最终正常结束且追踪有效时填写 |
| start_time | DATETIME(3) | 本轮开始时间 |
| finish_time | DATETIME(3) | 进入终态时填写，包含用户等待时间 |
| parent_turn_id | VARCHAR(36) | 后续可选，同一会话内实际依赖的更早轮次 |
| follow_up_type | VARCHAR(32) | 后续可选，用户追问类型 |
| reuse_strategy | VARCHAR(32) | 后续可选，记录降级后实际采用的策略 |

```mermaid
stateDiagram-v2
    [*] --> RUNNING
    RUNNING --> PAUSED
    PAUSED --> RUNNING
    PAUSED --> EXPIRED
    PAUSED --> CANCELLED
    RUNNING --> WAITING_REVIEW
    WAITING_REVIEW --> RUNNING
    WAITING_REVIEW --> CANCELLED
    RUNNING --> COMPLETED
    RUNNING --> FAILED
    RUNNING --> CANCELLED
```

- 新问题创建轮次时，在事务内锁定会话行，分配下一个 `turn_no`。同一会话的创建和评分采用相同的加锁顺序，避免并发插入或旧回答抢先改分。
- 后端在首次 SSE 响应中返回 `turnId`，后续消息与恢复请求沿用它。写消息时校验轮次所属会话。当前前端先保存用户消息，需调整为后端先创建轮次并关联该消息，避免重复保存。
- 收到 SSE 的 `complete` 不能直接判定可评分。当前暂停、暂停过期和等待审批也会结束流。只有最终正常完成才写入 `COMPLETED`，并校验回调来自当前执行，防止过期回调覆盖新状态。
- 本表只保留当前执行标识和最终 Trace。若将来需要逐段审计，再增加执行明细表。订阅、取消信号等运行时对象仍由现有组件管理。

## 4. chat_feedback 设计

建议独立建表。直接把星级放进 `chat_turn` 可以减少关联查询，但会把改分、同步重试、未来的评论与原因标签都放进执行生命周期中。独立表也便于筛选低分样本做评测。

以下为 MySQL 5.7 设计草案，依赖先创建 `chat_turn`，两表的关联列需使用相同字符集和排序规则。

```sql
CREATE TABLE chat_feedback (
    id BIGINT NOT NULL AUTO_INCREMENT,
    turn_id VARCHAR(36) NOT NULL,
    trace_id VARCHAR(32) NULL,
    score TINYINT NOT NULL,
    langfuse_synced TINYINT NOT NULL DEFAULT 0,
    version INT NOT NULL DEFAULT 1,
    create_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    update_time DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3)
        ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_feedback_turn (turn_id),
    KEY idx_feedback_trace (trace_id),
    KEY idx_feedback_score (score),
    KEY idx_feedback_created (create_time),
    CONSTRAINT fk_feedback_turn FOREIGN KEY (turn_id)
        REFERENCES chat_turn(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

- 一轮最多一条评分，假设当前是单用户会话。若支持多人独立评分，再调整为轮次与评分用户的组合唯一键。
- `trace_id` 由后端从本轮 `final_trace_id` 复制，记录实际同步目标，不接受客户端指定。MySQL 不保存完整 Trace。会话和智能体通过轮次关联查询，暂不冗余存储。
- 服务端校验星级为 1～5 的整数。MySQL 5.7 不可靠执行 CHECK 约束。H2 测试库需要单独的兼容建表语句。
- 会话软删除不会触发外键级联。删除时立即撤销评分资格，评分记录随轮次保留或清理，按数据保留策略执行。

## 5. 如何保证只有最新回答可以评分

```mermaid
sequenceDiagram
    participant UI as 前端
    participant API as 后端
    participant DB as MySQL
    participant LF as Langfuse
    API->>DB: 当前轮正常完成，保存最终 trace_id
    API-->>UI: complete 携带 turnId 和临时评分凭证
    UI->>API: 提交 sessionId、turnId、score 和凭证
    API->>DB: 锁定会话，检查最新轮次、状态和归属
    alt 资格已失效
        API-->>UI: 409，隐藏评分框
    else 允许评分
        API->>DB: 按 turn_id 写入或改分，提交事务
        API-->>UI: 返回已保存的星级
        API->>LF: 同步 user_rating 到最终 Trace
        LF-->>API: 同步结果
        API->>DB: 仅在版本匹配且同步成功时标记已同步
    end
```

1. 按 `session_id` 查询 `turn_no` 最大的轮次，再检查状态。不能先过滤已完成轮次，否则新问题正在运行或已经失败时，旧回答会重新变得可评分。
2. 关闭评分框、切换会话时，前端清除临时凭证并通知后端撤销。刷新后不从历史接口补发凭证。单实例可用内存保存并设置过期时间。页面退出通知可能丢失，如需严格拒绝旧请求，还需绑定页面实例并在重新加载时使旧实例失效。
3. 不评分或关闭时不创建反馈记录。允许改分时按 `turn_id` 更新，递增 `version` 并重置同步标记。MySQL 提交失败返回错误，不发送外部评分。
4. 对同一轮串行同步最新版本，避免旧请求晚到覆盖新分。使用稳定的 Langfuse score ID，实施前验证重复写入是否覆盖。同步失败保留 MySQL 评分及未同步状态，后续可补发。

## 6. 落地顺序与验收

1. **先建立轮次归属。** 新增 `chat_turn` 和可空的 `chat_message.turn_id`。旧消息继续展示，不凭相邻顺序猜测轮次，不为旧回答开放评分。
2. **再接评分。** 新增 `chat_feedback`，改造完成事件、资格校验、前端星级组件与 Langfuse 同步。原评分规格按 Trace 唯一，本稿建议改为按轮次唯一。能否改分、关闭 Langfuse 时是否隐藏评分框仍沿用原规格的待确认项。
3. **最后接多轮复用。** 增加追问依赖、复用策略与分析快照。用户追问时先检验会话归属、权限和快照有效性。评分本身不改变历史结果。

重点验证同轮暂停与审批后只产生一条评分、回退后评分指向最终 Trace、新问题刚发出即拒绝旧评分、跨会话提交被拒绝、连续改分后两端一致，以及 Langfuse 不可用时已提交的 MySQL 评分仍可查询。
