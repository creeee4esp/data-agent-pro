# Spec：走不下去时说明原因、轮次知识记录、用户补充全节点可见

- 日期：2026-12-30
- 状态：已实现（实现时的调整见第 10 节，补充记录见第 11 节）
- 读者：负责实现的开发者
- 相关文档：
  - [问答轮次、轮次产物与多轮追问](2026-12-28-chat-turn-follow-up-spec.md)：本文在它的轮次产物和多轮卡片上扩展
  - [暂停与引导](2026-12-22-run-pause-steer-spec.md)、[节点回退](2026-12-22-rewind-router-spec.md)：用户补充（`USER_STEERING`）和回退目标
- 后续：
  - 第二期：对话理解和 R1～R4 路线，写成多轮追问 spec 的扩展（第 8 节）
  - 第四期：后台知识整理，另写 spec，依赖本文的知识记录（第 8 节）

第 9 节列出了写本文时没有逐一核对代码的地方，实现前先确认。

## 1. 背景和目标

现在有几个问题：

- 流程走不下去时，用户看到的要么是固定提示（"未检索到相关数据表……流程已终止"），要么是一句技术信息（"SQL次数生成超限"），要么什么都没有就结束了。用户不知道为什么，也不知道下一步该做什么。
- 一轮做完后，下一轮的模型看不到上一轮的结论（报告没有记录），也不知道上一轮用了哪些知识。
- 用户运行中补充的信息，有 4 个调用模型的节点看不到，其中包括选表。

本期目标：

1. 任何地方走不下去，都结束这一轮，由模型告诉用户为什么、建议怎么做；能通过提问解决的就直接提问。用户的回答作为新的一轮，由模型根据多轮上下文理解。
2. 每轮记录用到了哪些知识（只记能找回来的标识）、报告的结论，写进下一轮能看到的多轮卡片。
3. 用户补充的信息，到这一轮结束前每个调用模型的节点都能看到。

不变的原则：

- 只有用户主动暂停后补充，才算同一轮。agent 不在一轮里停下来等用户。
- 提问和说明都记为这一轮的"回复"，不加专门的澄清标记、标签或状态。下一轮是不是在回答、能沿用到哪一步，由模型看多轮上下文判断。

## 2. 范围

| 本期 | 第二期以后 |
|---|---|
| 统一的"说明原因并结束"步骤（第 4.3 节） | 对话理解：合并意图识别和证据召回的问题改写，判断 R1～R4 |
| 每轮知识记录和卡片里的"知识"行（第 4.1 节） | 按知识记录沿用上一轮的知识（R2、R3） |
| 报告结论记为"回复"（第 4.2 节） | 只用上一轮结果回答（R4） |
| 4 个节点补上用户补充（第 4.4 节） | 规划、SQL 生成在执行中主动说"缺信息"（第三期） |
| 问题改写的提示词识别"上一轮在提问"（第 4.5 节） | 后台知识整理（第四期） |

不做：新的轮次状态；"等待澄清"的中断；新的追问类型；专门针对"回答提问"的路线规则。

## 3. 需求

| 编号 | 需求 |
|---|---|
| R1 | 流程在第 4.3 节列出的地方走不下去时，不再直接结束，由模型生成一段说明（原因 + 建议，或一个具体的问题），作为这一轮的回复 |
| R2 | 数据源没有激活、数据源没有初始化时，用固定提示，不调用模型 |
| R3 | 可行性评估判为需要澄清时，直接用它写好的问题作为回复，不再调用模型 |
| R4 | 每轮记录召回到的知识：业务知识记 ID 和名称，智能体知识记 ID、标题、类型，文档类再记块 ID。不记正文 |
| R5 | 多轮卡片增加一行"知识：名称；名称"，只列名称 |
| R6 | 报告开头有一段 2～3 句的结论，记为这一轮的回复，出现在下一轮的卡片里 |
| R7 | 意图识别、证据召回的问题改写、选表、agentic 表召回也能看到用户补充；后三者可以作为回退目标 |
| R8 | 问题改写能识别"上一轮 agent 在提问、这一句在回答"，把两轮合并成规范化问题 |
| R9 | 统一结束步骤的模型调用失败时，用固定模板说明原因，不能让这一轮没有回复 |

## 4. 改动

### 4.1 每轮知识记录

**记录什么**：新增产物类型 `ArtifactKind.EVIDENCE`，每轮一条（step_no = 0）：

```json
{"items": [
  {"kind": "BUSINESS_TERM", "id": 12, "name": "GMV"},
  {"kind": "AGENT_KNOWLEDGE", "type": "FAQ", "id": 100003, "name": "退款怎么算"},
  {"kind": "AGENT_KNOWLEDGE", "type": "DOCUMENT", "id": 5, "name": "订单分析规范", "chunkId": "<parentId>"}
]}
```

- 业务知识：`id` 取文档 metadata 的 `businessTermId`；`name` 是业务名词。metadata 里没有名词，按 ID 批量查 `business_knowledge` 得到（新增 mapper 方法 `selectByIds`）。
- 智能体知识：`id` 取 `agentKnowledgeId`，`type` 取 `concreteAgentKnowledgeType`，`name` 取知识标题（证据召回现在已经按 ID 查 `AgentKnowledge` 拿标题和答案，复用这次查询）。
- 文档类再记 `chunkId`：召回的是父块，取父块的 `parentId`；没有父子分块的旧数据取文档 ID。同一个文档的多个块记多条。
- 不记正文。召回不到任何知识时不写这条产物。

**怎么写入**：

- `EvidenceRecallNode` 在现有的 `EVIDENCE`（拼好的文字）之外，再写一个状态键 `EVIDENCE_ITEMS`（上面的 `items` 列表）。在 `DataAgentConfiguration` 里注册为 REPLACE，在 `NodeIoRegistry` 里登记为证据召回的输出。
- `TurnArtifactRecorder.after` 增加 `case EVIDENCE_RECALL_NODE`：读 `EVIDENCE_ITEMS`，保存为 `EVIDENCE` 产物。回退后重新召回时覆盖同一条。

**卡片**：`TurnHistory.format` 在"第 N 轮问"之后加一行，CONTEXT、LATEST、SUMMARY 三种详细程度都显示：

```
  知识：GMV；华东大区；订单分析规范
```

同名的只列一次，最多列 10 个，超出时写"等 N 条"。

**以后怎么取回**（第二期用，本期只保证记录够用）：

- 业务知识按 ID 查 `business_knowledge`，问答按 ID 查 `agent_knowledge`，文档按 `chunkId` 到向量库取父块。
- 已删除或关闭召回的跳过；之后会用新出现的词再检索一次补上。
- 取到的是当前内容。知识在两轮之间被修改时用新内容；第四期统计效果时，按知识的 `updated_time` 是否晚于轮次时间来区分。

### 4.2 报告结论记为"回复"

**现在**：报告节点输出一整篇 Markdown，存在 `RESULT`，不记产物；计划里的 `summaryAndRecommendations` 是规划时写的总结要求，不是结论。正常完成的轮次，卡片里没有"回复"行。

**改成**：

- `report-generator-plain.txt` 的输出要求增加一条：报告开头先写 `## 结论`，用 2～3 句话写最重要的结果，只写查询结果直接支持的事实和数字，不写建议；结果为空时写查询范围和"没有记录"。
- 用户自定义的报告优化内容不能去掉这一段（提示词里已经规定自定义内容不得覆盖输出协议，把这段写进输出协议）。
- `TurnArtifactRecorder.after` 增加 `case REPORT_GENERATOR_NODE`：从 `RESULT` 里取第一个 `## 结论` 标题到下一个标题之间的文字，去掉 Markdown 标记和代码块，按 `ANSWER_MAX_CHARS`（300 字）截断，保存为 `ANSWER` 产物。没有找到这个标题时，取第一个不是标题、表格、代码块的段落。

用户能看到这段结论，它就是报告的第一部分。只执行 SQL 的模式（nl2sqlOnly）不生成报告，也就没有结论，卡片和现在一样。

### 4.3 统一的"说明原因并结束"步骤

新增节点 `STOP_EXPLAIN_NODE`（类 `StopExplainNode`），出边只有 END。

**哪些地方改为进入这个节点**：

| 位置 | 现在 | 原因代码 | 交给模型的细节 |
|---|---|---|---|
| 表召回，数据源已初始化但一张相关的表都没找到 | 固定提示，END | `NO_RELEVANT_TABLE` | 用于检索的规范化问题 |
| 选表出现不可重试的错误，或者没有输出 | END | `TABLE_SELECTION_FAILED` | 错误信息 |
| 问题改写的输出解析失败或规范化问题为空 | END | `QUERY_UNDERSTANDING_FAILED` | 无 |
| 计划修复次数用完 | END | `PLAN_REPAIR_EXHAUSTED` | 最后一次校验错误 |
| SQL 生成次数用完 | 显示"SQL次数生成超限"，END | `SQL_RETRY_EXHAUSTED` | 当前步骤的指令、最后一次失败的原因（安全校验 / 执行报错 / 语义检查） |
| SQL 修复结果和失败的 SQL 相同 | END | `SQL_RETRY_UNCHANGED` | 当前步骤的指令、执行报错 |
| Python 执行失败且重试次数用完 | END | `PYTHON_RETRY_EXHAUSTED` | 当前步骤的指令、最后一次错误 |

各处写一个状态键 `STOP_REASON`（REPLACE），然后由对应的 dispatcher 送到 `STOP_EXPLAIN_NODE`：

```json
{"node": "SQL_GENERATE_NODE", "reason": "SQL_RETRY_EXHAUSTED",
 "detail": "第 2 步：统计各店铺复购率。最后一次执行报错：Unknown column 'repurchase_flag'"}
```

`detail` 超过 1000 字时截断。现有的过程提示（比如"SQL次数生成超限……"）照样在过程面板里显示，最终回复由这个节点给出。

**不进入这个节点的情况**（保持现状）：

| 情况 | 处理 |
|---|---|
| 意图识别判为闲聊 | 闲聊回复，END |
| 可行性评估判为需要澄清或闲聊 | 用它写好的 `content` 作为回复，END（R3） |
| 智能体没有激活的数据源 | 固定提示，END |
| 数据源没有初始化（向量库里没有这个数据源的表文档，`hasSchemaDocuments` 为 false） | 固定提示"数据源还没有初始化，请先在数据源管理中初始化"，END（R2）。现在的提示把"没初始化"和"没找到"混在一起，改为分开 |
| 计划审批被拒绝超过次数 | END（用户自己的选择） |
| 正常完成 | END |

**模型看到的内容**（新提示词 `prompts/stop-explain.txt`）：

- 多轮历史（`MULTI_TURN_CONTEXT`）
- 用户这一轮的原话、规范化问题
- 卡在哪一步、原因代码对应的中文说明、`detail`
- 这一轮找到的知识名称（`EVIDENCE_ITEMS`）、选中的表名（`TABLE_RELATION_OUTPUT`，有的话）
- 用户补充（`appendSteering`）

**提示词要点**：

- 先用一句话说明这次为什么没能完成，用用户能懂的话，不写节点名、类名、堆栈。
- 再给出下一步：如果缺的是用户能提供的信息（某个指标的含义、筛选值对应什么、数据在哪块业务里），就提一个具体的问题，尽量给出候选项；如果是数据确实没有，就说明当前能查哪些相关数据；如果是系统错误，就建议换个问法或稍后重试。
- 不编造数据，不声称已经查到了什么，不超过 200 字，纯文本。

**输出**：流式显示给用户，写入 `FINAL_ANSWER`。`TurnArtifactRecorder` 把 `STOP_EXPLAIN_NODE` 加进现有的 `recordAnswer` 分支，记为 `ANSWER`。

**兜底**（R9）：模型调用失败或返回空时，用固定模板："这次没能完成：{原因代码的中文说明}。可以换个说法，或者补充更具体的信息后再试。"

**轮次状态**：和现在一样，正常结束为 COMPLETED，可以评分。

**Langfuse**：根 trace 加标签 `stop:<reason>`，用来统计哪种原因最多。

**暂停**：下一个节点是 `STOP_EXPLAIN_NODE` 时可以暂停（现在只有下一个是 END 时不可暂停）。用户这时补充信息，回退路由可以选更早的节点重做。`STOP_EXPLAIN_NODE` 本身不作为回退目标。

### 4.4 用户补充全节点可见

| 节点 | 改法 | 加入回退目标 `NodeNames.STEERABLE` |
|---|---|---|
| 意图识别 | `buildIntentRecognitionPrompt` 的结果 `appendSteering` | 否（回到意图识别重做没有意义） |
| 证据召回的问题改写 | `buildEvidenceQueryRewritePrompt` 的结果 `appendSteering` | 是 |
| 选表 | `Nl2SqlService.fineSelect` 增加 steering 参数，`buildMixSelectorPrompt` 的结果 `appendSteering`；根据缺失建议补表的那次调用也加 | 是 |
| agentic 表召回 | `SchemaLinkRequest` 增加 `steering` 字段，`SchemaCompletionAgent` 的提示词 `appendSteering` | 只在 agentic 模式下加入 |
| 统一结束步骤 | 见第 4.3 节 | 否 |

`appendSteering` 的写法和现在一致：用户要求优先于默认推断，但不能越过表结构和安全规则。回退路由的提示词里候选节点的说明要补上新加入的节点。

### 4.5 问题改写识别"上一轮在提问"

`query-enhancement.txt` 的处理步骤里加一条，不加新的追问类型：

> 如果多轮历史里最近一轮只有"回复"、没有 SQL，而且回复是在向用户提问或说明缺少什么信息，最新输入在回答它：把那一轮的问题和这次的回答合起来，生成规范化问题；`based_on_turn` 填那一轮。用户的回答说明需要那一轮选表以外的数据时，`needs_new_data` 填 true。

示例里加一组：上一轮问"KMV 指什么"，这一轮回答定义，输出合并后的规范化问题。

能不能沿用上一轮的表，按现有的追问规则由模型的判断决定；沿用的表不够用时，现有的"表不够"兜底会改走完整流程。不加专门的规则。

## 5. 下一轮的模型看到的卡片

正常完成的一轮：

```
第 1 轮问：上个月华东的 GMV 是多少
  知识：GMV；华东大区
  理解："上个月"指 2025-11；GMV 按业务知识为已支付订单金额，不含退款
  口径：统计 2025-11-01 至 2025-11-30 华东地区已支付订单金额（不含退款）
  选表：dwd_trade_order(order_id, pay_amt, pay_time, pay_status, region_id)；dim_region(region_id, region_name)
  思路：关联地区表筛选华东，汇总已支付订单金额
  第 1 步 SQL：SELECT SUM(o.pay_amt) AS gmv FROM …
  第 1 步结果：1 行（gmv）：5678900
  回复：2025 年 11 月华东地区 GMV 为 567.89 万元。
```

走不下去的一轮：

```
第 2 轮问：上个月华东的 KMV 是多少
  知识：华东大区
  口径：统计 2025-11-01 至 2025-11-30 华东地区的 KMV
  选表：dwd_trade_order(…)；dim_region(…)
  回复：我不确定 KMV 指什么，没有找到相关的业务定义。能说明一下它的含义或计算方式吗？比如是买家数、订单数还是金额？
```

模型的区分方式：有 SQL 和结果的是做完的轮次，"回复"是结论；只有"回复"的是没查数的轮次，可能是闲聊、提问或说明原因。

## 6. 数据和配置

- 没有新表。`chat_turn_artifact.kind` 是字符串，新增 `EVIDENCE` 不需要改表结构（实现前确认没有枚举约束）。
- 新增状态键：`EVIDENCE_ITEMS`、`STOP_REASON`，都是 REPLACE。
- 新增提示词：`prompts/stop-explain.txt`；修改：`report-generator-plain.txt`、`query-enhancement.txt`、`rewind-router.txt`（候选节点说明）。
- 不新增配置项。

## 7. 测试

单元测试：

- `EvidenceRecallNode`：输出 `EVIDENCE_ITEMS`，业务知识带名称，文档类带 `chunkId`；没有召回时不输出。
- `TurnArtifactRecorder`：证据召回后写 `EVIDENCE`；报告后从 `## 结论` 提取并截断，没有结论标题时取第一段；统一结束步骤后写 `ANSWER`。
- `TurnHistory.format`：卡片有"知识"行；去重、超过 10 个时写"等 N 条"。
- 第 4.3 节每个位置：写 `STOP_REASON` 并路由到 `STOP_EXPLAIN_NODE`；数据源未初始化、没有激活数据源、需要澄清、闲聊仍然是 END。
- `StopExplainNode`：模型输出写入 `FINAL_ANSWER`；模型失败时用固定模板。
- 4 个节点的提示词里有用户补充；`STEERABLE` 包含证据召回和选表。
- `GraphServiceImpl.pauseStreamProcessing`：下一个节点是 `STOP_EXPLAIN_NODE` 时可以暂停。

图测试：参照 `FollowUpRouteGraphTest`，覆盖"SQL 重试用完 → 说明 → END"和"没找到表 → 说明 → END"。

评测：

- 现有 72 题跑一遍，准确率不下降（报告多了结论段，检查评分脚本是否受影响）。
- 人工构造 10 个走不下去的问题（不存在的指标、不存在的表、会让 SQL 反复出错的问题），检查回复是否说清原因、是否给出可操作的建议或具体的问题。
- 构造 5 组"提问 → 回答"的两轮对话，检查第二轮的规范化问题是否合并正确。

## 8. 和后续阶段的衔接

**第二期（对话理解和 R1～R4）**：写成[多轮追问 spec](2026-12-28-chat-turn-follow-up-spec.md) 的扩展。

- 合并意图识别和证据召回的问题改写为一次"对话理解"调用，同时判断和前面哪一轮有关、选 R1～R4。问题改写不再判断和哪一轮有关，只整理规范化问题和具体变化。
- R1 全新；R2 按本文的知识记录取回上一轮的知识，加上新词检索，重新找表；R3 沿用知识和表，从规划开始；R4 用上一轮保存的结果直接回答。
- 上一轮缺少这条路线需要的记录时降级。
- 用开关切换新旧入口，评测通过后默认打开。

**第三期**：规划、SQL 生成在执行中可以主动说"缺信息"，进入本文的统一结束步骤（新增原因代码）。

**第四期（后台知识整理）**：依赖本文的记录：

- `EVIDENCE` 产物：每轮用了哪些知识，用于统计 AI 写的知识被用了几次、效果如何。
- 统一结束步骤的回复和下一轮的 `parentTurnId`：找到"提问 → 回答 → 做成"的对话。
- 已有的 `STEERING` 产物和评分。

## 9. 实现前要核对的地方

- `chat_turn_artifact.kind` 是否有枚举约束或长度限制。
- 业务知识文档的 metadata 是否都有 `businessTermId`（旧数据）；智能体知识文档父块的 `parentId` 字段名，以及没有父子分块时的处理。
- `artifactService.save` 对同一轮同一类型是否为覆盖写入（回退后重新召回）。
- 选表的"根据缺失建议补表"路径（`Nl2SqlServiceImpl.fineSelect` 的私有重载）用的提示词，确认 steering 加在哪里。
- `SqlGenerateDispatcher` 里 `SQL_GENERATE_OUTPUT = END` 的所有来源，确认都属于第 4.3 节的两种 SQL 原因。
- 计划修复次数用完时，`PlanExecutorNode` 现在写了什么错误信息，作为 `detail`。
- `hasSchemaDocuments` 在 ES 和内存向量库下的耗时；表召回为 0 的情况不常见，可以接受一次额外查询。
- 72 题评测脚本是否解析报告正文，结论段是否影响评分。
- 前端：统一结束步骤的回复走现有的最终回复展示，确认不需要改动；过程面板里新节点的显示名。

## 10. 实现说明（和上文不同或补充的地方）

- **原因怎么得到**：表召回和 SQL 生成在发现问题时写 `STOP_REASON`。计划修复次数用完、选表没有结果、问题改写失败、Python 失败只在 dispatcher 里判断，dispatcher 不能写状态，所以由 `StopReasons.resolve` 按状态推断：先看 `STOP_REASON`，没有时依次看 `PYTHON_IS_SUCCESS`、`PLAN_VALIDATION_STATUS`、`SQL_GENERATE_COUNT`、问题改写的输出、`TABLE_RELATION_OUTPUT`。`StopExplainNode` 把最终用到的原因写回 `STOP_REASON`，Langfuse 的 `stop:<原因>` 标签从这里取。
- **Python**：重试次数用完时，`PythonExecuteNode` 本来就会进入降级模式继续分析，不会停下；只有 dispatcher 里极少走到的那条 END 分支改为进入说明节点。
- **固定提示也写成回复**：没有激活的数据源、数据源没初始化时，除了过程提示，还写 `FINAL_ANSWER`，记为这一轮的"回复"（以前用户只能在过程面板里看到）。
- **数据源是否初始化**：用 `AgentVectorStoreService.hasSchemaDocuments`；查询出错时按已初始化处理，交给模型说明。
- **agentic 表召回**：提示词能看到用户补充，但表召回节点没有加入回退目标（只在 agentic 模式下才读，回退目标是固定集合）；需要按补充重新召回时，回退到"查找业务知识"或"理解问题"会一起重跑。
- **选表**：`Nl2SqlService.fineSelect` 增加带 `userSteering` 的版本，旧签名作为默认方法保留（等于不带补充）。
- **知识名称**：业务知识的名称从文档正文"业务名词: X, 说明: …"里取，不再查库；智能体知识的标题复用证据召回里已有的那次查询。
- **报告结论**：报告流里的起止标记会和第一行连在一起，提取前先去掉；提取结果按产物的 1000 字截断，卡片里再按 300 字截断。

## 11. 补充：给后台整理多记的内容

后台整理知识（第四期）需要看到"错在哪、怎么改对的"，以下内容在对话运行时多记一点。都不改提示词，不影响回答。

| 内容 | 怎么记 |
|---|---|
| 失败的 SQL 尝试 | 新增步骤级产物 `ATTEMPT`：`{"attempts": [{"kind": "GUARD/SEMANTIC/EXECUTE", "sql", "reason"}]}`。安全校验、语义检查、执行这三个节点执行完时，如果 `SQL_REGENERATE_REASON` 表示失败，就追加一条；每步只保留最近 3 次，原因截断到 500 字。计划重做时随其他步骤产物一起清掉 |
| 没有查数就结束的原因 | `ANSWER` 产物多一个 `stopReason`：闲聊 `CHAT`；可行性评估的 `NEED_CLARIFICATION`、`FREE_CHAT`；没有数据源 `NO_DATASOURCE`；没初始化 `DATASOURCE_NOT_INITIALIZED`；统一结束步骤的原因代码。报告结论没有这个字段 |
| 补充后回到哪一步 | `STEERING` 产物每一条多一个 `rewoundTo`：回退路由选中的重做起点（节点 id） |
| 这一轮用的数据源 | `chat_turn` 加一列 `datasource_id`（升级脚本 `sql/upgrade/2026-12-30-chat-turn-datasource.sql`），轮次开始时写入智能体当时启用的数据源。不加外键，删数据源不删历史；旧轮次保留为空，不往回补 |

整理时现取、不额外记录的：计划（`PLAN`）、路线（`ROUTE`）、按 `EVIDENCE` 里的 id 取知识当前内容、按 `SCHEMA` 里的表名取选中列的注释和样例值。
