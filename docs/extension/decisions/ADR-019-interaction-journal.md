# ADR-019 模型与工具的本地交互记录

## 决策

沿用 ADR-018 的目录、追加序号、事件父链和独立 JSON 正文。只有同时启用 `spring.ai.alibaba.data-agent.run-recording.enabled` 和 `spring.ai.alibaba.data-agent.run-recording.interactions-enabled` 才扩展采集。两项默认关闭。仅在已审查数据的实例启用，使用独占、限制访问的本地持久卷。停用第二项并重启即可保留 S1/S2。升级后可回读旧事件，回退旧二进制前应隔离新版目录。

- 每次外层调用或流订阅创建独立会话。使用 OTel 和 Reactor Context 取得实际的 Execution 与 Node。后台摘要、标题、离线向量化、连通性测试、独立 MCP 请求不冒用在线节点。无法关联图的请求另建独立记录，节点为空。
- Event.interaction.schema_version 为 2。模型生成轮次用 model_call_id，HTTP 尝试用 model_attempt_id。同步重试依据同一 Spring Retry 上下文归组。计数须排除本地准备拒绝。底层传输库内部的重放不在本层可见。
- 同步记录 RestClient 拦截器收到的 JSON 和调用方实际读取的响应 JSON。流式请求限于 OpenAiApi 最终请求对象。按候选及工具索引拼装 SSE，遇到工具完成标记即可登记提议。缺完成标记的流不作为完整响应。流式 Usage 沿用 ADR-015 的协议判定。不得合计中间快照、历史或工具回传的用量。
- 工具以 provider_tool_call_id、内部 tool_call_id、执行 tool_execution_id 和接收方 receiver_call_id 区分。提议正文存供应商原始 ID。执行由原 ToolCallingManager 完成，1.1.2 依赖首个工具候选、执行顺序、名称和参数校验。歧义不猜测。外部 MCP 独立记请求。结果回传记录只证明请求体含消息及其响应状态，不推断模型采纳。后续消息携带历史结果可再次产生投递事件。
- ADR-016 的 SchemaToolTrace 继续承担原有 OTLP 统计，复用业务进入与拒绝信号。局部 Journal 通过尝试的 span_id 关联，原始正文不附加到 Span。默认注解转换器前记录工具值，转换仍交给框架。业务内部预览、筛选之前的数据库全量数据不额外读取。
- Payload 按 journal-v2 记录保存后的哈希、长度和省略路径。认证头不入库，原异常消息和隐藏推理正文不留存。单份正文沿用 16 MiB 上限，超限、损坏、脱敏与未提供分开解释。结构化快照无法保证任意自由文本均已匿名化。

## 取舍

单机同步追加便于故障定位，写入会增加延迟。无异步队列、无跨进程写锁、无自动重放。业务状态、观测完整性和写入结果分别核对。升级框架时需重验请求转换、重试上下文、工具回调顺序与流式终态。后续集中查询和多实例存储另行设计。
