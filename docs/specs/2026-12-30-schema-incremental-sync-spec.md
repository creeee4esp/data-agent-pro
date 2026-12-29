# Spec：数据源向量增量同步

- 日期：2026-12-30
- 状态：实现中
- 读者：负责实现的开发者
- 依赖：[数据源初始化改为后台任务](2026-12-29-schema-init-job-spec.md)（本文沿用其中的 `schema_init_job` 和执行框架）
- 后续：检查报告（差异预览、删除阈值、失效配置提示）和每天定时同步另行讨论；本文的结构快照和差异计算是它们的基础

## 1. 目标

选表或数据库表结构变化后，只处理变化的部分：

- 新增的表、列：生成向量；
- 删除的表、列（库里删了，或取消选择）：删除向量；
- 向量文本变了的文档（列名、类型、列注释、表注释）：重新生成向量；
- 只有 metadata 变了的文档（主键、非空、外键、表家族）：只改 metadata，不重算向量；
- 什么都没变：不写向量库。

全量重建保留，作为次要操作。

## 2. 需求

| 编号 | 需求 |
|---|---|
| R1 | 页面主按钮"同步"做增量同步；"全量重建"放在次要位置，需要二次确认 |
| R2 | 保存选表后自动提交一次增量同步 |
| R3 | 第一次增量同步时没有快照：从向量库里已有的文档生成快照，再比较。以前全量初始化或离线脚本写入的向量能直接接上，不用重跑 |
| R4 | 只在列文本变化或新增列时查样本值；样本值本身变化不触发任何更新 |
| R5 | 中途失败后重新同步，已完成的批次不重做，也不会留下重复文档 |
| R6 | 快照里的 Embedding 模型和当前启用的不一致时，拒绝增量同步，提示做全量重建 |
| R7 | 删除数据源时，同时删除它的向量和快照 |
| R8 | 同步结束后，关联图缓存（`SchemaGraphCache`）立即失效 |
| R9 | 任务结果显示新增、重算、更新、删除的文档数 |

不做：检查报告、删除阈值、定时同步、修改连接后自动标记。

## 3. 文档的组成

现有的文档格式不变（`DocumentConverterUtil`）：

| 文档 | 身份 | 向量文本 | 结构 metadata | 不参与比较的 metadata |
|---|---|---|---|---|
| 列 | (表名, 列名) | `列名; 表名 表注释; 类型; 列注释` | name、tableName、description、type、primary、notnull、vectorType、datasourceId、familyId、familyRepresentative | samples |
| 表 | (表名) | 表注释，没有注释时用表名 | schema、name、description、foreignKey、primaryKey、vectorType、datasourceId、familyId | — |

- **存储文本**：agentic 模式下表文档只存 metadata，content 为空（`StableElasticsearchVectorStore.metadataOnlyTables`），此时表文档的存储文本按空字符串计算。这样从 legacy 切到 agentic（或反过来）后，表文档会被判定为"文本变了"而重写一次。
- **文本哈希**：存储文本的 SHA-256。
- **结构哈希**：结构 metadata 按键排序后序列化成 JSON，再算 SHA-256。不含 samples（R4）。
- 表注释变化会让这张表所有列的文本都变，所以这些列都会重算。这是正确的结果。
- 表家族和外键依赖其他表，加一张表可能改变别的表的 familyId 或 foreignKey，但只改 metadata。

## 4. 数据模型

### 4.1 schema_doc_snapshot

每个向量文档一行，记录上次同步时的状态。

```sql
CREATE TABLE IF NOT EXISTS schema_doc_snapshot (
  id BIGINT NOT NULL AUTO_INCREMENT,
  datasource_id INT NOT NULL COMMENT '数据源ID',
  doc_type VARCHAR(16) NOT NULL COMMENT 'TABLE / COLUMN',
  table_name VARCHAR(255) COLLATE utf8mb4_bin NOT NULL COMMENT '表名',
  column_name VARCHAR(255) COLLATE utf8mb4_bin NOT NULL DEFAULT '' COMMENT '列名，表文档为空字符串',
  doc_id VARCHAR(64) NOT NULL COMMENT '向量库里的文档ID',
  text_hash CHAR(64) NOT NULL COMMENT '存储文本的 SHA-256',
  meta_hash CHAR(64) NOT NULL COMMENT '结构 metadata 的 SHA-256',
  embedding_model VARCHAR(512) NOT NULL COMMENT '生成向量的 Embedding 模型（provider|baseUrl|modelName|embeddingsPath）',
  update_time DATETIME(3) NOT NULL COMMENT '最后写入时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_schema_doc_snapshot (datasource_id, doc_type, table_name, column_name),
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '数据源向量文档的结构快照';
```

- 表名、列名用 `utf8mb4_bin`：MySQL 默认排序规则不区分大小写，PostgreSQL 等数据源里 `Orders` 和 `orders` 可以是两张表。
- 以后的检查报告就是拿这张表和库里当前的结构比较。

### 4.2 schema_init_job 增加的列

`schema_init_job` 增加以下列（全新安装在 `schema.sql` 里，已有的库由升级脚本 `2026-12-30-schema-doc-snapshot.sql` 用 `ALTER TABLE` 增加）：

| 列 | 说明 |
|---|---|
| `mode VARCHAR(16) NOT NULL DEFAULT 'FULL'` | INCREMENTAL 增量同步 / FULL 全量重建 |
| `docs_added INT NOT NULL DEFAULT 0` | 新增的文档数 |
| `docs_reembedded INT NOT NULL DEFAULT 0` | 文本变了、重新生成向量的文档数 |
| `docs_meta_updated INT NOT NULL DEFAULT 0` | 只改 metadata 的文档数 |
| `docs_deleted INT NOT NULL DEFAULT 0` | 删除的文档数 |

触发方式增加 `TABLES_SAVED`（保存选表后自动提交）。

## 5. 增量同步的流程

### 5.1 读取当前结构

1. 表的范围：这个数据源被所有智能体选中的表的并集（和全量一致）。
2. 外键：一次查询（`showForeignKeys`，不变）。
3. 表和表注释：一次查询（`fetchTables`，不变）。选中了但库里已经没有的表，在这里自然消失，后面按"删除"处理。
4. 列：新增 `showColumnsOfTables`，在同一个连接上读完所有表的列。
   - MySQL、PostgreSQL：每 500 张表一次系统表查询，返回的列信息和 `showColumns` 完全一致（同一套列、同样的类型转换）；
   - 其他数据库：默认实现，在同一个连接上逐表调用 `showColumns`。
   - 表名放进 SQL 前转义单引号。
5. 主键、外键、表家族：按全部表计算，方式和全量一致。

当前选表为空、或者一张表都没读到时，任务失败，不删除任何东西（和全量的"拒绝用空结构替换"一致）。

### 5.2 快照

- 快照存在：直接读出这个数据源的全部快照行。
- 快照不存在（R3）：分页读出向量库里这个数据源的全部表、列文档（不取向量字段），按第 3 节算出文本哈希和结构哈希，写入快照。Embedding 模型记为当前启用的模型（假定已有向量是它生成的）。同一个身份有多个文档时（以前失败的替换留下的），保留一个，其余加入删除列表。
- 模型检查（R6）：快照里有任何一行的模型和当前启用的不同，任务失败，原因"Embedding 模型已更换，请全量重建"。

### 5.3 比较

对当前结构里的每个文档，按身份找快照行：

| 情况 | 分类 |
|---|---|
| 没有快照行 | 新增 |
| 文本哈希不同 | 重算 |
| 文本相同，结构哈希不同 | 只改 metadata |
| 都相同 | 不变 |

快照里有、当前结构里没有的文档：删除。

### 5.4 应用

按表分批（每批最多 100 张表，或累计要生成向量的文档达到 `vector-store.write-batch-size`）。每批：

1. 对有"新增"或"重算"列的表查一次样本值，填到这些列文档的 samples 里；
2. 写入新增、重算的文档。文档 ID 由（数据源, 类型, 表名, 列名, 文本哈希）生成 UUID v3，确定且可重复：中途失败后重试会覆盖同一个 ID，不会产生重复文档（R5）；
3. 删除被重算文档的旧 ID；
4. 只改 metadata 的文档，按 ID 合并结构 metadata（ES 用 bulk update 脚本，内存向量库直接替换；Milvus 不支持，改为重新写入该文档）；
5. 在一个事务里更新这一批的快照行。

最后一批处理删除：删向量，再删快照行。

一批失败时，整个任务失败。已经完成的批次快照已更新，重试时这些表比较结果为"不变"。失败批次写入的新文档 ID 是确定的，重试时会被覆盖；如果重试前表结构又变了，残留的文档在下次全量重建时清除。

### 5.5 进度

- READING：`table_total` 为表数，每读完一批列加到 `table_done`；
- WRITING：`doc_total` 为新增 + 重算 + 只改 metadata + 删除的文档数，每处理完一批加到 `doc_done`；
- 结束时写入四个计数（R9）。没有任何变化时直接成功，`doc_total` 为 0。

## 6. 全量重建

流程和现在一样（读全部结构和样本值、生成全部文档、`replaceDocumentsByMetadata` 整体替换），最后在一个事务里用实际写入的文档重写这个数据源的全部快照行，模型记为当前启用的模型。`replaceDocumentsByMetadata` 改为返回实际写入的文档（ID 可能被换成新的）。

## 7. 任务和接口

- `POST /api/agent/{agentId}/datasources/init?mode=INCREMENTAL|FULL`，默认 INCREMENTAL。从空的向量库做增量同步，结果和全量一样，所以离线脚本和老的调用方不用改。
- `POST /tables` 保存选表成功后，对这个数据源提交一次增量同步（R2）。返回体的 `data` 是任务。
- 保存选表时这个数据源已有任务在执行：记下"结束后再同步一次"，任务结束后自动提交新的增量同步（只在本进程内记录，多实例时由用户再点一次同步）。
- 启动时自动初始化：向量已齐全时跳过（不变），否则提交增量同步（以前是全量）。
- 任务结束后（成功或失败）让关联图缓存失效（R8）。

## 8. 删除数据源（R7）

先按 datasourceId 删除向量库里的表、列文档（失败只记日志，不阻止删除），再删除数据库记录；快照行和任务记录由外键级联删除；关联图缓存失效。在 `DatasourceController` 里做，避免 `DatasourceServiceImpl` 和 `SchemaGraphCache` 循环依赖。

## 8.1 离线脚本

`tools/seed/schema_mx330.py` 直接改写 ES，写完后删除这个数据源的快照行，再保存选表。保存选表触发的增量同步会按 ES 现有文档重建快照，不重算向量。

## 9. 前端

- 主按钮"同步"，任务进行中禁用；次要按钮"全量重建"，弹确认框："会重新生成这个数据源的全部向量，表多时需要较长时间，确定吗？"
- 成功后显示"同步完成：新增 a、重算 b、更新 c、删除 d（时间）"，没有变化时显示"同步完成，没有变化"。全量重建显示"全量重建完成（时间，N 张表）"。
- 保存选表后提示"已保存 N 个表，正在同步"，并开始轮询。

## 10. 测试

- 比较：新增、重算、只改 metadata、不变、删除各一例；表注释变化使所有列重算；样本值变化不触发更新；agentic 模式下表文档的存储文本为空。
- 从向量库生成快照：哈希和直接生成的一致；重复身份保留一个、其余删除。
- 模型不一致时拒绝。
- 应用：确定的文档 ID；失败后重试不产生重复（用内存向量库）。
- `showColumnsOfTables`：MySQL 的 SQL 生成和转义；默认实现逐表调用。
- 快照 Mapper（H2）：唯一约束、批量写入、按数据源删除。
- 删除数据源时删除向量；保存选表后提交同步；任务结束后缓存失效。
- 前端：结果文字。
