# Spec：数据源初始化改为后台任务

- 日期：2026-12-29
- 状态：已实现
- 读者：负责实现的开发者
- 后续：增量同步（按表结构指纹只重算变化的表）另写 spec，断点续传和"保存选表后自动同步"放在那里做

## 1. 背景

"初始化当前智能体数据源"（`POST /api/agent/{agentId}/datasources/init`）读取选中表的结构和样本值，生成表、列文档并写入向量库。现在这个请求同步执行到全部完成才返回：

- large 档（3,298 张表、约 2.4 万个文档）要 25～35 分钟，页面一直转圈，看不到进度；
- 刷新页面、网络断开、网关超时之后，不知道成功没有；
- 接口跑在 WebFlux 的事件循环线程上，长时间阻塞会拖慢其他请求；
- `SchemaServiceImpl.schema` 吞掉异常只返回 `false`，失败原因到不了页面。

替换向量的方式本身是安全的：先写新文档，全部写完再删旧文档，失败时删掉已写入的新文档（`AgentVectorStoreServiceImpl.replaceDocumentsByMetadata`）。所以失败不会破坏正在使用的旧向量。

## 2. 需求

| 编号 | 需求 |
|---|---|
| R1 | 点初始化后接口立刻返回，初始化在后台执行 |
| R2 | 页面显示当前阶段和进度：读取表结构（已读表数/总表数）、写入向量（已写文档数/总文档数） |
| R3 | 刷新或重新打开页面后，能看到正在执行的任务和最近一次的结果 |
| R4 | 失败时显示失败原因，可以重试；旧向量在失败后照常可用 |
| R5 | 同一个数据源同一时间只有一个初始化任务。任务进行中再点初始化，返回进行中的那个任务，不重复执行 |
| R6 | 服务重启或进程退出导致任务中断时，任务最终标记为失败，不会一直显示"进行中" |
| R7 | 启动时对已发布智能体的自动初始化也走后台任务，页面上同样能看到 |
| R8 | 保存选表后提示"需要重新初始化才能生效"（不自动开始） |

不做：取消任务、断点续传、增量同步、保存选表后自动初始化。

## 3. 数据模型

### 3.1 schema_init_job

每次初始化一行，保留历史。

```sql
CREATE TABLE IF NOT EXISTS schema_init_job (
  id BIGINT NOT NULL AUTO_INCREMENT,
  datasource_id INT NOT NULL COMMENT '数据源ID',
  agent_id INT DEFAULT NULL COMMENT '发起任务的智能体ID',
  trigger_type VARCHAR(16) NOT NULL COMMENT '触发方式：MANUAL 页面点击，STARTUP 启动时自动初始化',
  status VARCHAR(16) NOT NULL COMMENT 'PENDING / RUNNING / SUCCEEDED / FAILED',
  phase VARCHAR(16) DEFAULT NULL COMMENT '当前阶段：READING 读取表结构，WRITING 写入向量',
  table_total INT NOT NULL DEFAULT 0 COMMENT '要读取的表数',
  table_done INT NOT NULL DEFAULT 0 COMMENT '已读取的表数',
  doc_total INT NOT NULL DEFAULT 0 COMMENT '要写入的文档数（表文档 + 列文档）',
  doc_done INT NOT NULL DEFAULT 0 COMMENT '已写入的文档数',
  error_msg VARCHAR(1000) DEFAULT NULL COMMENT '失败原因',
  active_key INT DEFAULT NULL COMMENT '任务未结束时等于 datasource_id，结束后置空；唯一索引保证一个数据源只有一个未结束的任务',
  create_time DATETIME(3) NOT NULL COMMENT '提交时间',
  start_time DATETIME(3) DEFAULT NULL COMMENT '开始执行时间',
  heartbeat_time DATETIME(3) NOT NULL COMMENT '最近一次心跳，执行中每隔几秒更新',
  finish_time DATETIME(3) DEFAULT NULL COMMENT '结束时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_schema_init_job_active (active_key),
  INDEX idx_schema_init_job_datasource (datasource_id, id),
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '数据源初始化任务';
```

- **一个数据源只有一个未结束的任务（R5）**：`active_key` 在 PENDING、RUNNING 时等于 `datasource_id`，进入终态时置空。MySQL 和 H2 的唯一索引都允许多个 NULL，所以历史任务不受影响，两个并发提交里只有一个能插入成功，不需要额外加锁。
- 向量按数据源存储（metadata 里的 `datasourceId`），多个智能体共用一个数据源时也共用同一份向量，所以任务按数据源互斥，而不是按智能体。
- 时间列由 Java 传入，和 `chat_turn` 等表一致。
- 删除数据源时级联删除它的任务记录。
- 已部署的 MySQL 用升级脚本 `sql/upgrade/2026-12-29-schema-init-job.sql`，执行一次。全新安装由 `schema.sql` / `schema-h2.sql` 建表。

### 3.2 状态

```
PENDING ──开始执行──▶ RUNNING ──成功──▶ SUCCEEDED
   │                    │
   └──心跳超时──▶ FAILED ◀──出错 / 心跳超时
```

- PENDING：已提交，等待线程。
- RUNNING：执行中。`phase` 先是 READING，开始写向量后变成 WRITING。
- `doc_done = doc_total` 而状态还是 RUNNING：新文档已写完，正在删除旧文档，页面显示"替换旧向量"。

## 4. 后端

### 4.1 接口

都在 `AgentDatasourceController`（`/api/agent/{agentId}/datasources`）下。

**提交**：`POST /init`

- 校验：智能体有启用的数据源，且选了表。不满足时返回 400，提示和现在一样。
- 数据源已有未结束的任务时，返回那个任务，`message` 为"已有初始化任务在进行"。
- 否则创建任务并返回，`message` 为"已开始初始化"。
- 返回体 `data` 是任务（4.2）。

**查询**：`GET /init/status`

- 返回当前启用数据源最近一次的任务；从没初始化过时 `data` 为 null。
- 智能体没有启用的数据源时 `data` 为 null（不报错，页面初次打开也会调用）。

### 4.2 任务的返回字段

`id, datasourceId, agentId, triggerType, status, phase, tableTotal, tableDone, docTotal, docDone, errorMsg, createTime, startTime, heartbeatTime, finishTime`。不返回 `active_key`。

### 4.3 执行

新的 `SchemaInitJobService`：

1. **提交**：先把心跳超时的任务标记为失败（4.4），再查这个数据源有没有未结束的任务，有就直接返回；没有就插入 PENDING 任务。插入撞上唯一索引时，说明另一个请求刚提交，返回那个任务。插入后交给专用线程池执行。
2. **线程池**：独立的线程池（默认 2 个线程，`schema-init.concurrency`），不和对话、检索共用的 `dbOperationExecutor` 抢线程。读取表结构时内部仍然用 `dbOperationExecutor` 并行读表，这一点不变。
3. **执行**：把任务改成 RUNNING（只改 PENDING 的；改不到说明任务已被判定超时，直接放弃），然后调用 `AgentDatasourceService.initializeSchema(agentId, datasourceId, tables, progress)`。表的范围和现在一样：这个数据源被所有智能体选中的表的并集。
4. **进度**：初始化过程通过 `SchemaInitProgress` 回调汇报进度，执行线程只更新内存里的计数。另有一个定时器每 5 秒（`schema-init.heartbeat-interval`）把计数和心跳时间写进数据库，所以写库频率和表数无关。汇报点：
   - 读取表结构：读到表清单时给出总表数；每读完一张表的列和样本值，已读表数加 1；
   - 写入向量：开始写时给出总文档数；每写完一批（`vector-store.write-batch-size`），已写文档数加上这一批的数量。
5. **结束**：成功写 SUCCEEDED；出错写 FAILED 和失败原因（最内层异常的类名和消息，截断到 1000 字）。结束时把 `active_key` 置空。结束语句只更新还没结束的任务：已经被判定超时的任务不会被改回成功。

`SchemaServiceImpl.schema()`（返回 Boolean，吞掉异常）保留给基准测试和离线脚本，新增会抛出异常的 `initialize(datasourceId, request, progress)`，`schema()` 改为调用它。

### 4.4 中断的任务（R6）

- 心跳超过 `schema-init.stale-after`（默认 60 秒）没有更新的 PENDING、RUNNING 任务，判定为中断，标记为 FAILED，原因"任务中断（服务重启或进程退出），请重试"。
- 检查时机：每次提交前；定时每 30 秒一次（启动后马上执行一次）。
- 服务关闭时线程池立即停止，正在执行的任务尽量标记为失败；来不及写的，由上面的超时检查兜底。服务器上后端启动需要一分钟以上，启动完成时旧任务已经超时，第一次检查就会把它标记为失败。
- 多实例部署时，只有心跳停止的任务会被判定为中断，不会误伤别的实例上正在执行的任务。

### 4.5 启动时的自动初始化（R7）

`AgentStartupInitialization` 对已发布的智能体，向量已齐全时照旧跳过；否则改为提交任务（触发方式 STARTUP），不再同步执行。多个智能体共用一个数据源时，第二次提交拿到的是同一个任务。

## 5. 前端

`pages/system/data-sources/index.vue`：

- 打开页面时调用 `GET /init/status`。任务未结束时每 3 秒查询一次，结束后停止；离开页面时停止。
- 按钮旁边显示任务状态：
  - 排队中 / 读取表结构 120/3298 / 写入向量 5000/24000 / 替换旧向量，配进度条；
  - 成功：完成时间；
  - 失败：失败原因，按钮文字变成"重新初始化"。
- 任务进行中时按钮显示"初始化中..."并禁用。
- 任务从进行中变成成功或失败时弹出提示。
- 保存选表成功后提示"已保存 N 个表，重新初始化后生效"（R8）。

状态文字、进度百分比放在 `app/utils/schemaInitJob.ts`，有单元测试。

## 6. 其他改动

- `tools/seed/seed_dataagent.py` 的 init 步骤：提交后每 10 秒查询一次，打印进度，失败时报错退出。
- `tools/seed/SchemaDocuments.java` 覆盖的 `replaceSchemaDocuments` 多了进度参数，同步修改。

## 7. 测试

- `SchemaInitJobService`：提交时复用未结束的任务；撞唯一索引时返回已有任务；成功、失败的状态和失败原因；任务已被判定超时时不再执行；进度写库。
- `SchemaInitJobMapper`（H2）：一个数据源只能有一个未结束的任务；结束后可以再提交；超时判定只影响心跳过期的任务。
- `SchemaServiceImpl`、`TableMetadataService`、`AgentVectorStoreServiceImpl`：进度回调的次数和数量。
- 控制器、启动初始化：改为提交任务。
- 前端 `schemaInitJob.ts`：各状态的文字和百分比。
