# Spec：追问复用扩展（沿用知识、用结果回答）

- 日期：2026-12-30
- 状态：已实现
- 扩展：[问答轮次与多轮追问](2026-12-28-chat-turn-follow-up-spec.md) 第 6 节。实现那里留到第二版的 EXTEND 和 ABOUT_RESULT
- 依赖：[轮次知识记录](2026-12-30-turn-context-and-stop-explain-spec.md)（`EVIDENCE` 产物）

## 1. 做了什么

问题改写的追问判断、提示词、输出都不变，只改判断之后怎么做：

| 类型 | 之前 | 现在 |
|---|---|---|
| NEW 新问题 | 完整流程 | 不变 |
| REFINE 在上一轮基础上修改 | 沿用表 | 沿用表，**并沿用那一轮的知识** |
| EXTEND 需要新数据 | 完整流程 | 重新找表，**沿用那一轮的知识** |
| ABOUT_RESULT 只问结果 | 完整流程 | **用那一轮保存的结果直接回答**；回答不了按 REFINE 处理 |

```
… → 问题改写 ─┬─ NEW / EXTEND / 不能沿用 → 表召回 → 选表 → …
              ├─ REFINE → 追问复用 → 规划 → …
              └─ ABOUT_RESULT（那一轮有结果）→ 用结果回答 ─┬─ 回答了 → END
                                                           └─ 回答不了 → 按 REFINE 处理
```

## 2. 沿用知识（`KnowledgeCarryOver`，不调模型）

- 时机：问题改写给出路线后，类型不是 NEW、有依据的轮次时。
- 按那一轮 `EVIDENCE` 产物里的 id 取当前内容，这一轮已经召回到的跳过：
  - 业务知识：按 id 查库；已删除、关闭召回、不是当前数据源的跳过。
  - 问答：按 id 查库；已删除、关闭召回的跳过。
  - 文档块：按父块 id 拼回正文（`AgentKnowledgeRetriever.loadParentTexts`）；没有父子分块的旧数据取不到，跳过。
- 追加到 `EVIDENCE` 末尾，标题"沿用第 N 轮用到的知识："；条目并进 `EVIDENCE_ITEMS`，这一轮的 `EVIDENCE` 产物随之更新。
- 问题改写自己看到的仍是这一轮召回的知识；表召回、选表、规划、SQL 生成看到的是合并后的。

## 3. 用结果回答（`ResultAnswerNode`）

- 进入条件：类型 ABOUT_RESULT、那一轮有执行成功的 SQL（轮次索引的 `hasResult`）、`reuse-enabled` 打开。路线 `executed = RESULT`。
- 模型看到：多轮历史、用户补充、那一轮每一步的指令、SQL、保存的结果行（最多 `turn.result-max-rows` 行，注明共多少行）、用户的问题。提示词 `prompts/result-answer.txt`。
- 输出：回答文字写进 `FINAL_ANSWER`，记为这一轮的回复；输出 `NEED_REQUERY`、模型失败或取不到结果时，路线改为 REFINE 的做法（能沿用表就沿用，否则完整流程），`fallback` 写原因。

## 4. 其他

- `FollowUpRouter`：ABOUT_RESULT 有结果时 `executed = RESULT`，否则按 REFINE 判断（以前固定完整流程）；EXTEND 仍是完整流程（知识的沿用在问题改写节点里做）。
- 记录：用结果回答的回复写 `ANSWER`；改为重新查询时更新 `ROUTE`。
- 回退：用结果回答可以作为回退目标。
- 前端：过程面板显示"根据之前的结果回答"。
