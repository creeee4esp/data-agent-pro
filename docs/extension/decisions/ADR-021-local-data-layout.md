# ADR-021 本地数据目录与评测入口兼容

2026-12-14。延续 [模型比较](ADR-017-model-cost-comparison.md)、[Run Journal](ADR-018-run-journal.md)、[交互记录](ADR-019-interaction-journal.md)和[归档查询](ADR-020-run-archive.md)。

构建清理可能连带删除旧 target 下的评测产物，工作目录也会随启动工具变化。Java LocalDataPaths 和 Python gen.local_data 使用同名环境变量和平台默认值，分开存储用户上传、向量、归档、缓存与评测。拒绝相对根和可识别的 Git 仓库内根目录。组件显式覆盖项保留原行为，由部署者负责目录权限和合法位置。配置解析不自动建目录。

不拆分 Run 文件布局，不改变哈希、事件及权限语义。自动搬移无法排除并发写入和同名快照冲突，升级采用停写、复制、校验、切换和独立回读，保留原件。沿用旧默认归档的部署可继续工作。评测以用途命名，旧命令名仅作兼容，历史批准指纹不自动更新。详细路径与操作见[入口指南](../guides/local-data-and-benchmarks.md)。
