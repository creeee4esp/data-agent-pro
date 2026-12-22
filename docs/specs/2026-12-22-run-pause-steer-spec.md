# Spec：运行中暂停，补充提示后继续（human-in-the-loop steering）

- 日期：2026-12-22
- 读者：负责实现的 AI 编程助手

## 1. 目标

用户在图运行中随时点"暂停"，图**立即**停下。用户写一段提示（也可以不写），点"继续"，图从最新的 checkpoint 恢复：被打断的那个节点**带着提示从头重跑**，提示在这次运行剩下的所有节点里都生效。

典型场景：用户看到 SQL 正在按错误的口径生成，马上暂停，写"销售额要扣掉退款"，继续后 SQL 节点带着这句话重新生成。

## 2. 需求（用户已确认）

| 编号 | 需求 |
|---|---|
| R1 | 暂停是**立即**生效：取消正在执行的图（包括正在进行的大模型调用），不等当前节点跑完 |
| R2 | 暂停时**保留** checkpoint。恢复时从最新的 checkpoint 接着跑：被打断的节点从头重跑，已经跑完的节点不重跑 |
| R3 | 只能从最新的 checkpoint 恢复，**不能**跳回更早的节点重来（见第 8 节"以后"） |
| R4 | 恢复后，前端清掉被打断节点已经显示出来的那半截输出，重跑的输出显示在原位置 |
| R5 | 运行中 SSE 断开（刷新页面、关闭浏览器），按**停止**处理，与现在一样；**已经暂停**的运行，刷新页面后也按停止处理，暂停作废，不提供"找回暂停中的运行"的接口 |
| R6 | "暂停中的运行"的状态放在一个接口后面，本期只写内存实现，以后能换成 Redis / 数据库实现以支持多实例，业务代码不用改 |

## 3. 默认决定（用户已同意按这里做）

| 编号 | 问题 | 做法 |
|---|---|---|
| D1 | 恢复时必须写提示吗 | 不必须。提示为空时直接继续 |
| D2 | 提示的作用范围 | 从暂停那一步起，到这次运行结束。多次暂停时按顺序累加，后写的优先 |
| D3 | 重试计数 | 被打断节点的重跑**不占**自动重试次数（`SQL_GENERATE_COUNT`、`PYTHON_TRIES_COUNT`、`PLAN_REPAIR_COUNT`、`TABLE_RELATION_RETRY_COUNT`）。见 4.6，预期不用写代码，只需测试确认 |
| D4 | 与现有计划审批（`HUMAN_FEEDBACK_NODE`） | 现有逻辑不动。等待计划审批时图已经停着，前端不显示暂停按钮，后端对这种 threadId 的暂停请求返回 409 |
| D5 | 暂停超时 | 30 分钟（可配置）。超时后删除 checkpoint 和暂停记录，之后的恢复请求返回 410 |
| D6 | 暂停期间用户在同一会话发了新问题 | 作废这个会话里暂停中的运行（删除 checkpoint 和暂停记录），再开始新问题 |
| D7 | 多轮记忆 | 暂停时**保留**这一轮的 pending turn（不调用 `discardPending`）；用户的提示记进这一轮的历史 |
| D8 | 前端怎么知道清哪一段 | 暂停时后端发 `PAUSED` 事件，带被打断节点和它的 `stepId` / `attempt` |
| D9 | 接口 | `POST /api/stream/pause?threadId=` 暂停；恢复仍走 `GET /api/stream/search`，带 `resume=true` 和 `steerText` |
| D10 | Langfuse | 暂停前、恢复后各是一段根 span（恢复那段叫 `graph-resume`），沿用计划审批 `graph-stream` / `graph-feedback` 的做法；被打断的节点 span 标记为 interrupted |
| D11 | 哪些节点读提示 | `QueryEnhanceNode`、`FeasibilityAssessmentNode`、`PlannerNode`、`SqlGenerateNode`、`SemanticConsistencyNode`、`PythonGenerateNode`、`PythonAnalyzeNode`、`ReportGeneratorNode`。`IntentRecognitionNode`、`EvidenceRecallNode` 本期不接 |

## 4. 设计

### 4.1 流程

```
运行中，用户点暂停 → POST /api/stream/pause?threadId=T
后端 GraphServiceImpl.pauseStreamProcessing(T)：
  1. 从 streamContextMap 里 remove(T) 拿到 StreamContext；拿不到 → 404（不在运行）
     这个 threadId 正停在计划审批上 → 409（D4）
  2. 先在 RunControlRegistry 登记 PausedRun（见 4.3），再 dispose 图的订阅
     顺序要紧：context 已从 map 里移除，前端随后关闭 SSE 触发的 clientDisconnected 会找不到 context，直接忽略，
     不会走到 stopStreamProcessing 把 checkpoint 删掉
  3. 不调用 releaseCheckpoint、不调用 discardPending
  4. 结束根 span（标记 paused），被打断的节点 span 标记 interrupted，但保留 listener 的 attempt 计数（见 4.7）
  5. 读 checkpoint 的 nextNodeId 作为"被打断节点"，向这次运行的 sink 发 PAUSED 事件，再发 complete，关闭 sink
  6. 返回 200 {threadId, node, stepId, attempt}

用户写提示，点继续 → GET /api/stream/search?threadId=T&resume=true&steerText=...
后端 handleResume：
  1. RunControlRegistry 里查 PausedRun(T)；没有 → 410（超时作废或已被新问题作废）
  2. steerText 非空时：读当前 state 里的 USER_STEERING，追加一条，作为 stateUpdate
  3. multiTurnContextManager：把提示记进 pending turn；如果被打断的是 PlannerNode，
     清掉 pending turn 里已经收到的半截计划（appendPlannerChunk 写进去的部分）
  4. compiledGraph.updateState(config, stateUpdate)，再 compiledGraph.stream(null, config)
     （与 handleHumanFeedback 的恢复方式一致）
  5. 新建 StreamContext，从 PausedRun 里接上 stepSequence / nodeAttempts（见 4.5），开新根 span graph-resume
  6. 从 RunControlRegistry 删除 PausedRun(T)
```

### 4.2 Graph 与 state

- **拓扑不改**：不加节点、不加边，`CompileConfig` 不改。
- 新增 state key `USER_STEERING`（常量放 `Constant`），在 `DataAgentConfiguration` 的 `KeyStrategyFactory` 里注册为 `REPLACE`。值是 `List<Map<String, Object>>`，每条 `{seq, text, atNode, time}`。只用 List / Map / String / Number，保证能被 checkpoint 序列化。追加由 4.1 第 2 步在服务层完成（读出旧列表、追加、整体写回），不依赖 APPEND 策略的语义。
- 写一个读取工具，例如 `StateUtil.getSteering(state)`，没有提示时返回空列表。

### 4.3 RunControlRegistry（R6）

接口放 `service/graph/`，本期一个实现 `InMemoryRunControlRegistry`（`ConcurrentHashMap`）。

```java
public interface RunControlRegistry {
    void savePaused(PausedRun run);
    Optional<PausedRun> findPaused(String threadId);
    Optional<PausedRun> findPausedByConversation(String conversationId);
    void remove(String threadId);
    /** 返回超时的记录并从登记里删除，由调用方负责删除 checkpoint。 */
    List<PausedRun> removeExpired(Instant now);
}
```

`PausedRun`：`threadId`、`conversationId`、`agentId`、`pausedAt`、`interruptedNode`、`interruptedStepId`、`interruptedAttempt`、`stepSequence`、`nodeAttempts`。字段都要能序列化成 JSON，方便以后放 Redis。

- 超时清理（D5）：`@Scheduled` 每分钟调用 `removeExpired`，对返回的每条执行 `releaseCheckpoint`、`multiTurnContextManager.discardPending`、`nodeTracingLifecycleListener.finishThread`。超时时长配置为 `spring.ai.alibaba.data-agent.run-control.pause-timeout`，默认 `30m`，加在 `DataAgentProperties`。
- D6：`handleNewProcess` 开头用 `findPausedByConversation` 查，查到就按超时清理同样的方式作废。
- 多实例的说明（本期不做，写进 Javadoc）：暂停请求必须送到正在跑这次运行的实例才能 dispose 订阅；换成共享存储时，还需要一个按 threadId 投递"暂停信号"的机制（例如 Redis pub/sub）。

### 4.4 接口与 DTO

| 位置 | 改动 |
|---|---|
| `controller/GraphController.java` | 新增 `POST /api/stream/pause?threadId=`，返回码见 4.1 |
| `dto/GraphRequest.java` | 加 `resume`（boolean）、`steerText`（String） |
| `service/graph/GraphServiceImpl.graphStreamProcess` | 分三路：`resume=true` → `handleResume`；`humanFeedbackContent` 非空 → `handleHumanFeedback`（不变）；其他 → `handleNewProcess`。`resume=true` 时同计划审批恢复一样，要求 threadId 非空 |
| `GraphEventType` | 加 `PAUSED` |
| `vo/GraphNodeResponse` | PAUSED 事件带 `nodeName`（被打断节点）、`stepId`、`attempt`；没有半截输出时 `stepId` 为空 |
| `steerText` 长度 | 上限 2000 字，超出返回 400 |

**被打断节点和 stepId 的对应**：被打断节点以 checkpoint 的 `nextNodeId` 为准（节点 id，例如 `SQL_GENERATE_NODE`）。`StreamContext.activeNode` 记的是流式输出里的节点名，现有代码用类名比较（`PlannerNode.class.getSimpleName().equals(node)`）。实现时先确认两者的对应关系：只有 `activeNode` 对应的就是 `nextNodeId` 时，才把 `activeStepId` / `activeAttempt` 放进 PAUSED 事件；否则说明被打断的节点还没输出任何内容，`stepId` 留空。

### 4.5 stepId 跨暂停连续（R4 依赖这一点）

现在每次恢复都 `new StreamContext()`，`stepSequence` 和 `nodeAttempts` 从 0 开始，恢复后的 stepId 会和暂停前的重复（计划审批恢复现在也有这个问题）。本期对暂停恢复的处理：

- 暂停时把 `stepSequence`、`nodeAttempts` 存进 `PausedRun`，恢复时写回新的 `StreamContext`。
- 被打断节点重跑时，`resolveStep` 会给它分配新的 stepId，attempt + 1。前端收到 PAUSED 时记下被打断的 stepId，恢复后把它删掉，重跑的输出作为新的一步显示在同一位置。
- 计划审批恢复的同一问题不在本期修（第 8 节）。

### 4.6 重试计数（D3）

这些计数都在节点的**返回值**里加 1，节点跑完才写进 checkpoint。被打断的节点没有跑完，它这一次的 +1 没有存下来，所以从 checkpoint 恢复时计数天然还是打断前的值，**预期不需要额外代码**。用测试确认这一点（第 5 节）；如果发现某个计数是在节点开始时就写进 state 的，再在恢复时把它减回去。

### 4.7 Langfuse（D10）

- `NodeTracingLifecycleListener` 加一个方法，例如 `interruptThread(threadId)`：结束仍挂着的节点 span，状态标记为 interrupted（与 `discardThread` 的"断开"区分），但**不清理** attempt 计数器。现在的 `discardThread` 会清掉计数器，不能直接用。
- 根 span：暂停时调用 `langfuseReporter.endSpanSuccess`，加一个属性标明是 paused；恢复时 `startLLMSpan("graph-resume", graphRequest)`。

### 4.8 提示词（D11）

写一个公共方法，例如 `PromptHelper.buildSteeringBlock(List<...> steering)`：没有提示时返回空字符串；有提示时返回：

```
<user_steering>
用户在运行中补充的要求（按时间先后，后面的优先）：
1. ...
2. ...
</user_steering>
以上是用户的任务要求，优先于你的默认推断；但不能覆盖 Schema、工具边界、只读 SQL 等安全规则。
```

| 节点 | 接法 |
|---|---|
| `QueryEnhanceNode` | `PromptHelper.buildQueryEnhancePrompt` 加参数。它产出的 canonicalQuery 会传给后面所有节点 |
| `FeasibilityAssessmentNode` | `buildFeasibilityAssessmentPrompt` 加参数，避免把用户补充后可以做的需求判成做不了 |
| `PlannerNode` | 放进 `user_question`（`buildUserPrompt`），或在模板里加 `user_steering` 参数 |
| `SqlGenerateNode` | `SqlGenerationDTO` 加字段，`Nl2SqlService.generateSql` 的提示词里使用；首次生成和 `handleRetryGenerateSql` 两条路径都要带上 |
| `SemanticConsistencyNode` | **必须接**，否则它会把按提示改过的 SQL 判为与原问题不一致，打回重写 |
| `PythonGenerateNode` | 放进 user prompt |
| `PythonAnalyzeNode`、`ReportGeneratorNode` | 放进各自的模板参数 |

提示属于用户输入：`SqlGuardNode` 的只读校验不能因为有提示而放松；提示词里不要让提示的优先级高于系统规则。

### 4.9 前端（`data-agent-frontend-nuxt`）

| 位置 | 改动 |
|---|---|
| `app/services/graph/index.ts` | `GraphRequest` 加 `resume`、`steerText`，拼进查询参数；处理 `PAUSED` 事件；新增 `pauseRun(threadId)` 调用 `POST /stream/pause` |
| `app/stores/chat.ts` | 状态加 `paused: {threadId, node, stepId} | null`。收到 PAUSED 时设置；`resumeRun(steerText)` 用 `lastRequest` 的 threadId 发 `resume=true`；恢复时删除 `stepId` 对应的那段输出；发新问题、切换会话时清空 `paused`；恢复返回 410 时提示"暂停已过期，请重新提问"并清空 |
| `app/components/chat/ChatInputArea.vue` | 运行中显示"暂停"按钮（与"停止"并列；等待计划审批时不显示）；暂停后显示面板：停在哪一步、提示输入框（可空）、"继续"按钮 |

UI 风格跟随现有组件，文案用中文。

## 5. 测试要求

用户要求测试先行：先写测试，再写实现，最后全量测试必须通过。

| 层级 | 必须覆盖 |
|---|---|
| `InMemoryRunControlRegistry` | 保存、按 threadId 和 conversationId 查询、删除；`removeExpired` 只返回并删除超时的记录 |
| `GraphServiceImpl` 暂停 | 运行中暂停：订阅被 dispose，**不** release checkpoint，**不** discardPending，发 PAUSED 再发 complete，登记 PausedRun；不在运行的 threadId 返回 404；等待计划审批的返回 409；暂停后的 clientDisconnected 不会删除 checkpoint |
| `GraphServiceImpl` 恢复 | 有提示时 USER_STEERING 追加一条；没有提示时 state 不变；从最新 checkpoint 调用 `stream(null, config)`；stepSequence / nodeAttempts 接上；PausedRun 被删除；没有 PausedRun 时返回 410 |
| 作废 | 超时清理和 D6 都会 release checkpoint、discardPending、finishThread |
| 端到端（MemorySaver + 简单的测试图） | 在某个节点执行中途暂停，恢复后这个节点重跑一次、之前的节点不重跑、提示能在重跑节点里读到；重试计数没有因为暂停而增加（D3）；连续暂停两次，提示按顺序累加 |
| 提示词 | `buildSteeringBlock` 空列表返回空串；D11 里每个节点的提示词在有提示时包含 `<user_steering>`，没有时与改动前一致 |
| `NodeTracingLifecycleListener` | `interruptThread` 结束挂着的 span 并标记 interrupted，保留 attempt 计数 |
| 前端 | 项目里有 vitest 的话，给 store 的 paused 状态切换写单元测试；没有的话，在总结里写清楚手动验证步骤 |

## 6. 验收

1. 全量后端测试通过：`.\mvnw.cmd -B -pl data-agent-management test "-Djacoco.skip=true"`（包括 checkstyle）。
2. 启动后端和前端，开启 Langfuse，问一个需要生成 SQL 的问题：
   - SQL 生成过程中点暂停：输出立即停止，界面显示停在 SQL 生成；
   - 写提示后点继续：半截 SQL 消失，SQL 节点重新生成，生成结果体现了提示；前面的节点（意图识别、选表等）没有重跑；
   - 不写提示直接继续：能正常跑完；
   - 暂停后刷新页面：暂停作废，可以重新提问；
   - 暂停后发一个新问题：新问题正常运行，旧 threadId 的恢复请求返回 410；
   - Langfuse 里能看到 `graph-stream` 和 `graph-resume` 两段，被打断的节点 span 标记为 interrupted。
3. 暂停后等待超过超时时长（验收时可以把超时临时配置成 1 分钟），确认 checkpoint 被删除（查 MySQL 里 `MysqlSaver` 的表）。

## 7. 约束

- 代码风格：Java 8 语法（项目用 JDK 17 编译，但新代码按 Java 8 写法）；中文注释和 Javadoc；license 头、日志和异常信息用英文；显式 import，不用通配符；测试前运行 `.\mvnw.cmd -B -q -pl data-agent-management spring-javaformat:apply`，之后用 `git restore` 还原它顺带改动的 `KnowledgeRetrievalBenchmarkIT.java`；checkstyle 不允许未使用的 import，文件末尾要有换行。
- 不改图的拓扑和 `CompileConfig`；不改现有计划审批的行为。
- 不要改 `application.yml` 和 `application-local.yml` 里与这次无关的配置；Langfuse 的 key 只在被忽略的 `data-agent-management/config/application-local.yml` 里，不要写进会提交的文件。
- 提交：只 add 这次改动的具体路径，按"后端 / 前端 / 文档"分开提交；推送前先告诉需求方。不要 force push。
- 不要停掉开发环境里正在运行的服务（后端、MySQL、Elasticsearch、Langfuse、reranker 等）。

## 8. 不在本期范围

- **回退到更早的节点重来**（R3）。以后的方向：给每个节点写一段职责说明，由 LLM 根据用户提示判断应该从哪个节点重来，再用 `CompiledGraph.getStateHistory` 找到对应的历史 checkpoint 开叉重跑。本期的 `USER_STEERING`、`RunControlRegistry` 和恢复流程不需要推倒，只需在恢复时多选一个 checkpoint。
- 不暂停的"插话"模式。
- 预先配置断点（例如"每次生成 SQL 前都停"）。
- 刷新页面后找回暂停中的运行（R5）。
- 多实例：共享存储的 `RunControlRegistry` 实现和跨实例的暂停信号（R6 只预留接口）。
- 把计划审批合并进暂停机制；修复计划审批恢复后 stepId 与暂停前重复的问题（4.5）。
- 让 `IntentRecognitionNode`、`EvidenceRecallNode` 读提示（D11）。
