# ADR-016 Schema 补全工具观测

## 适用范围

仅覆盖 SchemaCompletionAgent 的同步工具循环。模型观测启用且 `model-observability.schema-tools-enabled=true` 时才装饰回调。工具开关默认关闭，保持原有启用工具列表、工具定义、预算、Prompt、模型重试与 SQL 校验。输出依赖现有模型观测通道，兼容 SHADOW 和正式模型计量。

## 关联证据

1. 现有 Chat Span 在同步 HTTP 尝试结束时记录响应中的 `tool.proposed`。Span ID 就是本次 `model_call_id`。重试另有 Span ID，直到拿到成功响应才推进轮次。
2. Spring AI 1.1.2 的 DefaultToolCallingManager 使用首个含工具的候选并按列表顺序执行，回调签名不包含 Tool Call ID。只在顺序、工具名、参数一致时关联。无法匹配的执行挂在补全汇总下，不能猜测父模型。
3. 每条提议对应一个 `schema.tool`，父级为提出它的模型。分别检查 `proposed`、`callback_started` 和 `executed`。执行指进入检索、表查询或 SQL runner，不能证明数据库已执行成功。超预算、只读拒绝、依赖未就绪均可在执行前返回。
4. 只核对后续请求末尾本轮的 TOOL 消息，核对序号、ID、名称和回调结果。框架转换的异常消息单列为 `framework_error`。有匹配消息且下一轮返回成功响应记为 `accepted`，失败尝试记为 `unconfirmed`，没有证据记为 `not_observed`。这不能证明模型采纳了结果。
5. 延迟到下一次成功响应或补全收尾时导出工具 Span，时间戳保留实际回调区间。工具事件记录业务执行起止，耗时按单调时钟计算，不含等待下一轮模型响应的时间。

## 汇总与隐私

`schema.completion` 与模型同属节点，通过 `schema_completion_id` 关联。工具和补全均不写 Usage。按 Graph Run、Trace、节点和 attempt、工具名、模型 Span ID、工具 ID 摘要分组。统计提议数和执行数时分别按布尔字段过滤。拒绝和超预算单列，失败数包含依赖不可用、业务失败、异常及取消。总耗时只含已开始执行的调用，跨组平均耗时用总耗时除以实际执行数。没有执行时不输出平均值。

只输出白名单中的工具名、固定用途、长度、时间、状态及关联信息。工具 ID 在进程内按原值关联，导出 SHA-256 摘要。不得导出原始工具参数、SQL、工具结果、样本、异常消息或模型思维过程。工具用途来自工具定义，无法从协议推断模型动机。回退和工具失败共同出现也不证明因果关系。

升级 Spring AI 时，应再次验证候选选择、回调顺序、消息转换、异常处理与重试。若改成异步或并行工具管理器，需改用框架明确传递的逐次调用标识。
