# Spec：业务知识绑定数据源与知识库筛选

- 日期：2026-12-29
- 状态：待审核
- 读者：负责后端实现的开发者，以及对接接口的前端开发者
- 关联：[数据源初始化改为后台任务](2026-12-29-schema-init-job-spec.md)（schema 向量按 `datasourceId` 存储和检索的做法沿用自这里）

## 1. 背景

现在 `business_knowledge` 只通过 `agent_id` 归属智能体，没有数据源维度。一个智能体可以关联多个数据源，但业务知识是全智能体共享的，切换启用数据源后会把其他数据源（甚至其他业务库）的名词一起召回。`semantic_model` 和 schema 向量已经按 `datasource_id` 隔离，业务知识的粒度与它们不一致。

`agent_knowledge` 只归属智能体，这是合理的；但分页查询接口现在强制要求 `agentId`，无法按“全部智能体”查看，也无法在前端做智能体筛选。

本 spec 定义这两部分的后端数据模型、接口、向量和检索改动，并给出前端对接的接口契约。

## 2. 需求

| 编号 | 需求 |
|---|---|
| R1 | 每条业务知识同时归属一个智能体和一个数据源；新建时两者都必填，且数据源必须已关联到该智能体 |
| R2 | 业务知识列表支持按 `agentId` + 可选 `datasourceId` 筛选，`keyword` 与之组合；返回体带 `datasourceId` |
| R3 | 业务知识的向量文档 metadata 增加 `datasourceId`；对话召回业务知识时只查当前启用数据源下的知识 |
| R4 | 智能体没有启用数据源时，业务知识不召回，但智能体知识照常召回 |
| R5 | 修改数据源归属、召回开关、重试向量化、刷新向量、删除、删除数据源后，数据库与向量库保持一致 |
| R6 | 已有数据能升级：升级脚本不回填旧行，`datasource_id` 暂时允许为 NULL；实现后用脚本把旧业务知识统一绑定到电商智能体（agent 1）及其启用数据源，同时修改 MySQL 行和向量库 metadata；旧向量不用重新生成 |
| R7 | 智能体知识分页查询的 `agentId` 改为可选：传了按智能体筛选，不传返回全部智能体的知识；创建时仍必须指定智能体 |
| R8 | 前端业务知识页可按数据源筛选、新建/编辑时选择数据源；智能体知识页可按智能体筛选 |

不做：业务知识与数据源的多对多绑定、跨数据源共享的全局业务知识、智能体知识绑定数据源、按数据源划分智能体知识、数据源解绑智能体时自动删除业务知识。

## 3. 规则

### 3.1 业务知识的归属

- 归属由 `(agent_id, datasource_id)` 确定，一行只能有一个数据源。
- 数据源关联指 `agent_datasource` 中存在 `(agent_id, datasource_id)`，**不要求 `is_active = 1`**。页面可以维护未启用数据源的业务知识，切换启用后即可召回。
- 新建必须提供 `datasourceId`。更新时 `agentId` 不能改，`datasourceId` 可以改到同一智能体关联的其他数据源。
- 升级时现有行的 `datasource_id` 先保留为 NULL（“未绑定”），升级脚本不做自动回填。实现完成后用 `tools/seed/bind_business_knowledge.py` 把旧行业务知识统一绑定到电商智能体（agent 1）的启用数据源，并同步修改向量库 metadata；绑定前未绑定行在列表里能看到，但不能召回，编辑时选择数据源也可补绑。

### 3.2 召回范围

- 每次对话只使用智能体**当前启用的数据源**（`AgentDatasourceMapper.selectActiveDatasourceIdByAgentId`），与 schema 召回保持一致。
- 业务知识按 `agentId + vectorType=businessTerm + datasourceId + recall=true` 召回；智能体知识仍只按 `agentId` 召回，不传数据源条件。

### 3.3 向量文档身份

业务知识向量文档的身份是 `(agentId, vectorType=businessTerm, businessTermId)`，`datasourceId` 只是文档 metadata 属性，不进入替换/删除时的匹配条件。

这样修改数据源归属时，按同一身份替换旧文档，不会留下另一个数据源下的旧向量。检索时才用 `datasourceId` 过滤。

## 4. 数据模型

### 4.1 business_knowledge

新增一列、两个索引和一个外键：

```sql
ALTER TABLE business_knowledge
  ADD COLUMN datasource_id INT DEFAULT NULL COMMENT '所属数据源ID；仅历史未绑定行为 NULL' AFTER agent_id,
  ADD INDEX idx_business_knowledge_agent_ds (agent_id, datasource_id),
  ADD INDEX idx_business_knowledge_datasource (datasource_id);
```

```sql
ALTER TABLE business_knowledge
  ADD CONSTRAINT fk_business_knowledge_datasource
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE;
```

- 列可空是为了让升级脚本在存在“智能体没有任何数据源关联”的脏数据时也能执行完。接口层新建/召回都要求非空。
- 删除数据源时数据库行由外键级联删除；向量在删除数据源前显式清理（5.5）。
- `agent_knowledge` 不改表结构。

### 4.2 已部署库的升级脚本与旧数据绑定

新增 `data-agent-management/src/main/resources/sql/upgrade/2026-12-29-business-knowledge-datasource.sql`，在部署新后端前执行一次。脚本只改结构，不回填旧数据：

```sql
-- 旧数据的 datasource_id 故意保留为 NULL，由 tools/seed/bind_business_knowledge.py 统一绑定到电商智能体，
-- 同时修改 MySQL 和向量库 metadata。
ALTER TABLE business_knowledge
  ADD COLUMN datasource_id INT DEFAULT NULL COMMENT '所属数据源ID；仅历史未绑定行为 NULL' AFTER agent_id,
  ADD INDEX idx_business_knowledge_agent_ds (agent_id, datasource_id),
  ADD INDEX idx_business_knowledge_datasource (datasource_id),
  ADD CONSTRAINT fk_business_knowledge_datasource
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE;
```

旧数据绑定由 `tools/seed/bind_business_knowledge.py` 完成（MySQL + ES metadata 同时修改）：

- 目标智能体默认 `agent 1`（电商订单分析智能体）；目标数据源默认取该智能体 `agent_datasource` 中 `is_active = 1` 的数据源，没有启用项时取 `datasource_id` 最小的关联项。可通过 `BIND_AGENT_ID` / `BIND_DATASOURCE_ID` 覆盖。
- 先对 ES 中 `metadata.vectorType = businessTerm` 且 `metadata.businessTermId` 属于旧行的文档执行 `_update_by_query`，写入 `metadata.agentId`、`metadata.datasourceId`、`metadata.recall`（不重新生成向量）。
- 再执行 `UPDATE business_knowledge SET agent_id = 目标智能体, datasource_id = 目标数据源 WHERE id IN (...) AND datasource_id IS NULL`。
- 先改 ES 再改 MySQL：ES 失败时数据库仍保留 NULL 标记，修复后可重复执行；脚本会打印绑定行数、更新文档数和剩余未绑定行数。
- 部署环境存在 `deploy/.env` 时自动通过 `docker compose exec` 调用容器内 mysql / ES，否则直连 `MYSQL_*` / `ES_URL`。

### 4.3 全新安装与测试 schema

- `sql/schema.sql`：`business_knowledge` 增加 `datasource_id`、上述索引和 `fk_business_knowledge_datasource`。
  `datasource` 表现在定义在 `business_knowledge` 之后，MySQL 建表时外键引用的表必须已存在：把 `datasource` 的建表语句挪到 `business_knowledge` 之前，或把该外键改成建表后的 `ALTER TABLE`。推荐直接挪位置。
- `sql/h2/schema-h2.sql`、`src/test/resources/sql/schema.sql` 同步增加列、索引、外键。
- `sql/data.sql`、`sql/h2/data-h2.sql`：数据源和 `agent_datasource` 的示例数据要挪到业务知识之前插入（否则外键校验失败），业务知识示例行补 `datasource_id`：
  - MySQL 示例：id 1～5 都属于数据源 1（id 1～3 是 agent 1，id 4～5 是 agent 2 的未启用关联）；
  - H2 示例：id 1～2 归数据源 3（agent 1 的启用源），id 3 归数据源 1（agent 2）。
  - `ON DUPLICATE KEY UPDATE` 不要覆盖已有行的 `datasource_id`，避免每次启动把用户手工改过的归属重置回种子值。

### 4.4 向量文档 metadata

`DocumentConverterUtil.convertBusinessKnowledgeToDocument` 增加：

```java
metadata.put(Constant.DATASOURCE_ID, businessKnowledge.getDatasourceId().toString());
```

取值和 schema 文档一致，都是字符串。已绑定但缺少该字段的文档由 5.4 在启动时补写；升级前的未绑定旧文档由 4.2 的绑定脚本补写。

## 5. 后端

### 5.1 业务知识接口

控制器：`BusinessKnowledgeController`（`/api/business-knowledge`）。

**列表 / 搜索**

```http
GET /api/business-knowledge?agentId=1&datasourceId=3&keyword=GMV
```

- `agentId`：必填，保持不变。
- `datasourceId`：可选。传了只返回该数据源下的业务知识；不传返回该智能体全部数据源（包括未绑定的历史行，方便页面发现并修复）。
- `keyword`：可选，匹配 `business_term` / `description` / `synonyms`，与两个筛选条件同时生效（AND）。
- 返回项新增 `datasourceId`，类型 `Long`，未绑定历史行为 `null`。

**详情**：`GET /api/business-knowledge/{id}` 返回体新增 `datasourceId`。

**新建**

```json
{
  "businessTerm": "GMV",
  "description": "GMV = ...",
  "synonyms": "流水,交易额",
  "isRecall": true,
  "agentId": 1,
  "datasourceId": 3
}
```

- `datasourceId` 必填。校验 `(agentId, datasourceId)` 在 `agent_datasource` 中存在（启用或未启用都算），否则返回 400。
- 写入数据库后同步写入带 `datasourceId` metadata 的向量，流程不变。

**更新**

```json
{
  "businessTerm": "GMV",
  "description": "GMV = ...",
  "synonyms": "流水,交易额",
  "agentId": 1,
  "datasourceId": 3
}
```

- 请求体新增可选 `datasourceId`。不传保持原归属；传了必须与当前行所属智能体关联，否则 400。
- `agentId` 仍必填，但必须等于当前行 `agent_id`，否则 400（不支持把知识移到别的智能体）。
- 修改 `datasourceId` 时，按 3.3 的身份匹配替换旧向量：旧数据源下不会残留同一条知识，新文档带新的 `datasourceId`。
- 未绑定的历史行可以通过传 `datasourceId` 完成补绑。

**其他操作**

| 接口 | 行为 |
|---|---|
| `DELETE /{id}` | 不变；向量按 `(agentId, vectorType, businessTermId)` 删除，不依赖 `datasourceId` |
| `POST /recall/{id}?isRecall=` | 要求已绑定数据源；未绑定且尝试开启/关闭召回时返回 400，提示先绑定数据源。更新 metadata 时同时写 `recall` 和 `datasourceId`，匹配条件不含 `datasourceId` |
| `POST /retry-embedding/{id}` | 要求已绑定数据源，否则 400；重新写入的向量带 `datasourceId` |
| `POST /refresh-vector-store?agentId=` | 参数不变。重写该智能体**所有已绑定**数据源的知识，向量替换范围仍是 `(agentId, vectorType)`，因此能顺带清掉没有 `datasourceId` 的旧文档；未绑定行跳过且不改 `embedding_status`。若该智能体没有已绑定行，则删除它的全部业务知识向量 |

### 5.2 Mapper、实体和 DTO

- `BusinessKnowledge`、`BusinessKnowledgeVO`：增加 `Long datasourceId`。
- `CreateBusinessKnowledgeDTO`：增加 `@NotNull` 的 `Long datasourceId`。
- `UpdateBusinessKnowledgeDTO`：增加可选的 `Long datasourceId`。
- `BusinessKnowledgeConverter`：创建、VO 转换都带上 `datasourceId`。
- `BusinessKnowledgeMapper`：
  - `selectByAgentId(agentId, datasourceId)`、`searchInAgent(agentId, datasourceId, keyword)`：加可选 `AND datasource_id = #{datasourceId}`（用 `<if>`）；`datasourceId` 为 null 时不加条件。
  - `insert` 写入 `datasource_id`；`updateById` 的 `<if>` 增加 `datasource_id`。
  - `selectRecalledKnowledgeIds(agentId, datasourceId)`：增加 `AND datasource_id = #{datasourceId}`，供非 metadata 模式回退使用。
  - 新增按 `datasource_id` 查询（不过滤 `is_deleted`）的方法，删除数据源前清理向量用。
- `BusinessKnowledgeService` 对应方法签名增加 `datasourceId` 参数；调用方与测试同步修改。

### 5.3 向量检索

- `AgentSearchRequest` 增加 `Integer datasourceId`；`AgentVectorStoreService` 增加带 `datasourceId` 的检索重载，原有接口委托为 `datasourceId = null`。
- `DynamicFilterService` 增加带 `datasourceId` 的重载（或参数）：
  - `vectorType = businessTerm` 时 `datasourceId` 必传；为 null 直接返回 `null`（不召回），不能退化成按智能体查全部。
  - 向量库支持改 metadata 时（ES）：条件为 `agentId == ? AND vectorType == 'businessTerm' AND datasourceId == ? AND recall == true`，`datasourceId` 是字符串比较。
  - 不支持改 metadata 时：查 `selectRecalledKnowledgeIds(agentId, datasourceId)` 拿本数据源下已召回的 ID，再拼 `agentId + vectorType + IN ids`。这条路径**不加** metadata `datasourceId` 条件，所以旧向量即使没有该字段也能按数据库结果召回。
  - `vectorType = agentKnowledge` 时行为完全不变，忽略 `datasourceId`。
- `EvidenceRecallNode`：
  - 用 `AgentDatasourceMapper.selectActiveDatasourceIdByAgentId` 取当前启用数据源；
  - 业务知识检索传入该 `datasourceId`；智能体知识检索不传；
  - 启用数据源为 null 时只跳过业务知识并记录日志，智能体知识仍照常召回（R4）；
  - 业务知识检索失败仍只记警告并继续，不影响智能体知识。

### 5.4 启动时的向量 metadata 修复

`AgentStartupInitialization.syncRecallFlags()` 扩展：

- 向量库支持改 metadata 时，业务知识按 `(agentId, datasourceId, recall)` 分组，把每条已绑定知识的 `recall` 和 `datasourceId` 一起写回文档 metadata；不重新生成向量。
- 未绑定行跳过，其旧文档不会被检索到。
- 智能体知识部分不变。
- 幂等，每次启动执行一次；旧版本写入的、缺少 `datasourceId` 的 ES 文档在第一次启动修复后即可按新规则召回。
- 不支持改 metadata 的向量库不需要修复，检索走 5.3 的数据库 ID 回退。

升级后的手工兜底：如启动修复因向量库异常未完成，调用 `POST /api/business-knowledge/refresh-vector-store?agentId={agentId}` 可重写该智能体的全部已绑定业务知识。升级前的旧行保持 `datasource_id IS NULL`，启动修复会跳过它们，需先执行 4.2 的绑定脚本。

### 5.5 删除数据源

`DatasourceController.deleteDatasource` 在 `datasourceService.deleteDatasource(id)` 之前：

1. 查出 `business_knowledge` 中 `datasource_id = id` 的行；
2. 按 `(agentId, vectorType=businessTerm, businessTermId)` 删除这些行的向量；
3. 失败只记日志，不阻止删除；
4. 随后删除数据源，业务知识行由 `fk_business_knowledge_datasource` 级联删除，`agent_datasource` 照旧级联删除。

从智能体移除某个数据源关联（`removeDatasourceFromAgent`）不删除业务知识，行仍保留绑定关系；数据源重新关联并启用后可以继续使用。

### 5.6 智能体知识分页接口

`POST /api/agent-knowledge/query/page` 请求体：

```json
{
  "agentId": 1,
  "title": "订单",
  "type": "QA",
  "embeddingStatus": "COMPLETED",
  "pageNum": 1,
  "pageSize": 10
}
```

- `agentId` 从必填改为可选，传值时校验 `>= 1`；不传表示查询全部智能体。
- `selectByConditionsWithPage` / `countByConditions` 改为动态条件：`agentId != null` 时加 `agent_id = #{queryDTO.agentId}`，其余 title/type/embeddingStatus 和 `is_deleted = 0` 不变；列表和总数的条件必须一致。
- 返回结构不变，`AgentKnowledgeVO` 已有 `agentId`，前端可用 `/api/agent` 列表映射智能体名称。
- 创建接口 `POST /api/agent-knowledge/create` 仍要求 `agentId`；不涉及数据源。
- `AgentKnowledgeQueryDTO` 去掉 `agentId` 的 `@NotNull`，改为可选并校验最小值；分页参数校验保持不变。

## 6. 前端契约（供前端实现）

### 6.1 业务知识页（`pages/knowledge/business.vue`）

- 顶部/筛选区增加“数据源”下拉：选项为“全部数据源” + `GET /api/agent/{agentId}/datasources` 返回的该智能体关联数据源；默认“全部数据源”或当前启用数据源（建议默认当前启用，便于和召回范围一致）。
- 下拉变化时调用 `GET /api/business-knowledge?agentId=&datasourceId=&keyword=`，选“全部”时省略 `datasourceId`；切换全局智能体时重新加载数据源选项并重置筛选。
- 列表展示所属数据源名称；`datasourceId` 为 null 显示“未绑定”。
- 新建/编辑表单增加数据源下拉，选项来自智能体关联数据源；新建必选（默认当前启用数据源），编辑可修改数据源以支持补绑/迁移。
- 提交的创建/更新 payload 带 `datasourceId`；未绑定行在绑定前禁用召回/重试操作或展示后端 400 提示。

### 6.2 智能体知识页（`pages/knowledge/agents.vue`）

- 筛选区增加“所属智能体”下拉：“全部智能体” + 智能体列表；选择具体智能体时 `query/page` 带 `agentId`，选“全部”时不传 `agentId`（不要传 0）。
- 若路由带 `agentId` 可作为初始筛选值；切换筛选时 `pageNum` 重置为 1。
- 列表增加“所属智能体”列（用智能体列表映射名称）。
- 新建知识时必须确定一个智能体：筛选为具体智能体时默认它，筛选为“全部”时在弹窗里选择。

## 7. 升级与兼容步骤

1. 执行升级脚本 `2026-12-29-business-knowledge-datasource.sql`（只加列/索引/外键，旧行保持 NULL）；
2. 部署并重启后端，启动任务把已绑定行的 `datasourceId` / `recall` 写回已有业务知识向量的 metadata；未绑定旧行跳过；
3. 执行 `python tools/seed/bind_business_knowledge.py`，把 `datasource_id IS NULL` 的旧业务知识绑定到电商智能体（agent 1）的启用数据源，同时更新 MySQL 行和 ES 向量 metadata；
4. 验证：每个智能体启用数据源切换后，业务知识只召回该数据源下的条目；剩余未绑定行在列表显示“未绑定”且不召回。

已有数据不需要重新 embed。large 环境（`datasourceId=3` 为启用源）现有 60 条业务知识会由绑定脚本统一绑定到 agent 1 和数据源 3，脚本同时更新向量 metadata，随后即可按数据源 3 召回。

## 8. 测试

- Mapper（H2）：按 `agentId` + `datasourceId` / 不传 `datasourceId` 查询；关键词与数据源组合；`selectRecalledKnowledgeIds` 按数据源过滤；插入/更新 `datasource_id`。
- Service：新建时数据源未关联智能体返回 400；合法关联（含未启用）成功；不传 `datasourceId` 失败；更新不能改 `agentId`、可以改 `datasourceId`；未绑定行不能召回/重试；刷新跳过未绑定行。
- `DocumentConverterUtil`：业务知识文档 metadata 含字符串 `datasourceId`；未绑定时不生成可召回文档。
- `DynamicFilterService`：业务知识带数据源时生成四条件过滤；`datasourceId` 为空返回空过滤；智能体知识过滤不受影响。
- `EvidenceRecallNode`：传入启用数据源；无启用数据源时业务知识为空、智能体知识仍有结果。
- 启动修复：把缺失/不一致的 `datasourceId`、`recall` metadata 写回，不重新计算向量；未绑定行跳过。
- 旧数据绑定脚本：`tools/seed/bind_business_knowledge.py` 同时更新 MySQL 的 `agent_id` / `datasource_id` 与 ES metadata 的 `agentId` / `datasourceId` / `recall`。
- 删除数据源：按业务知识行删除向量；向量删除失败不阻止数据库删除。
- 智能体知识：`agentId` 不传返回全部、传值只返回该智能体；列表与 count 条件一致；`agentId=0` 校验失败。
- 现有相关测试同步更新：`BusinessKnowledgeServiceImplTest`、`BusinessKnowledgeControllerTest`、`DocumentConverterUtilTest`、`DynamicFilterServiceTest`、`AgentKnowledgeServiceImplTest`、`AgentKnowledgeControllerTest`、`AgentStartupInitializationTest`。

## 9. 约束与不做

- 业务知识与数据源是一对一归属，不做多对多。
- 智能体知识不绑定数据源，检索仍按智能体进行；本次只改分页列表的筛选能力。
- 不支持把业务知识从一个智能体移动到另一个智能体。
- 数据源解绑智能体不会删除业务知识，也不自动改数据源归属。
- 升级脚本不回填旧行；旧行业务知识由 `tools/seed/bind_business_knowledge.py` 统一绑定到电商智能体，剩余未绑定行可在前端补绑。

## 10. 验收

1. 同一个智能体下两个数据源各建一条业务知识，列表按数据源筛选互不混入；`keyword` 与数据源筛选同时生效。
2. 切换智能体启用数据源后，对话只召回当前启用数据源的业务知识；未启用数据源和未绑定行不出现；agent knowledge 正常召回。
3. 把一条业务知识改到同智能体另一个数据源后，原数据源列表和召回中都消失，新数据源可见且可召回，向量库中没有重复文档。
4. 删除数据源后，其 `business_knowledge` 行和业务知识向量被清理；删除失败只记日志。
5. 老库升级后无需重新 embedding：执行绑定脚本后旧行的 MySQL 与 ES metadata 都绑定到电商智能体及数据源，large 环境 60 条业务知识按数据源 3 可召回；剩余未绑定行显示“未绑定”，补绑后可召回。
6. 智能体知识分页接口不传 `agentId` 返回全部智能体，传 `agentId` 只返回该智能体，分页总数与列表一致。
