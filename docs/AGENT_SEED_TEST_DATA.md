# 导入本地测试数据（给 AI 助手的操作指南）

本文写给帮用户搭环境的 AI 编程助手。用户拿到仓库后，可以直接对助手说"按 `docs/AGENT_SEED_TEST_DATA.md` 帮我导入测试数据"。

完成后的状态：

- MySQL 里有三档合成数仓 `enterprise_dw_s` / `_m` / `_l`（另有 M0 档 `enterprise_dw`）；
- 后端元数据库 `saa_data_agent` 里有 Embedding 模型、测试数据源（绑定到智能体 1，勾选全部表）、业务知识 60 条、智能体知识 1,071 条（913 篇文档 + 158 条 QA / FAQ）；
- Elasticsearch 索引里有这个数据源的表和列向量，以及全部知识向量。

## 0. 助手须知

- 每一步先检查、再执行，执行完对照"预期"核对。不符合预期就停下，向用户说明现象和你的判断，不要跳步。
- **以下操作必须先征得用户同意**：删除或覆盖已有数据库（`build_all.py` 会 DROP 同名库）、删除或重建 ES 索引、停止用户正在运行的服务（Ollama、后端）、修改 MySQL 全局配置。
- 不要结束或重启用户的 Elasticsearch 进程。
- 耗时步骤先告诉用户预计时间。后台服务要用不阻塞的方式启动（Windows 用 `Start-Process`，输出重定向到日志文件，不要在同一条命令里等待它退出），再用单独的短命令查看日志。
- 访问本机服务时绕过 HTTP 代理（公司网络常设了 `HTTP_PROXY`）：PowerShell 里先 `$env:HTTP_PROXY=""; $env:HTTPS_PROXY=""`，curl 加 `--noproxy "*"`。本文的 Python 脚本已自动绕过代理。
- Windows 下运行 Python 前设置 `$env:PYTHONIOENCODING="utf-8"`，否则中文输出会报 `UnicodeEncodeError`。
- 下文命令以 PowerShell 为主（Windows 下 curl 写成 `curl.exe`），bash 用户换成等价写法即可。

## 1. 预检

逐项检查，把结果汇总给用户；有不满足的先解决再往下走。

| 项目 | 检查命令 | 要求 / 预期 |
|---|---|---|
| Python | `python --version` | 3.10 及以上（已验证 3.13） |
| Python 依赖 | `python -m pip install -r tools/dataset-gen/requirements.txt` | 装上 PyMySQL、PyYAML |
| JDK | `java -version` | 17 |
| MySQL 版本 | `mysql -uroot -p -e "SELECT VERSION()"` | 8.0.x（已验证 8.0.43）。找不到 `mysql` 命令时问用户 MySQL 安装路径，之后用环境变量 `MYSQL_CLI` 指向 `mysql` 可执行文件 |
| MySQL 账号 | 同上能连上 | 默认 `root` / `root`、`127.0.0.1:3306`；不同的话见第 2 步 |
| MySQL 配置 | `SELECT @@local_infile, @@table_open_cache, @@table_definition_cache` | `1`、≥ 8000、≥ 8000（large 档有 3,000 多张表）。不满足时征得同意后执行 `SET GLOBAL local_infile=1; SET GLOBAL table_open_cache=8000; SET GLOBAL table_definition_cache=8000;`，并建议用户写进 `my.ini` / `my.cnf` 的 `[mysqld]` 段 |
| Elasticsearch 是否启动 | `curl.exe -s --noproxy "*" http://127.0.0.1:9201` | 返回带 `version.number` 的 JSON。本地配置默认 9201（Windows 上 9200 常被 wslrelay 占用）；用户的 ES 在别的地址时，记下地址，后面通过环境变量 `ELASTICSEARCH_URIS` 和 `ES_URL` 传入 |
| ES 版本 | 同上 `version.number` | 8.x。后端用的客户端是 elasticsearch-java 8.18.0，已验证 ES 8.18.7；7.x、9.x 未验证，遇到兼容问题先告诉用户 |
| ES 安全认证 | 上一条若返回 401 | 说明开启了安全认证。问用户账号密码，启动后端时设置 `SPRING_ELASTICSEARCH_USERNAME` / `SPRING_ELASTICSEARCH_PASSWORD`，并在调用 `curl` 时加 `-u 用户:密码`（`seed_dataagent.py verify` 步骤不支持认证，可跳过） |
| ES 健康 | `curl.exe -s --noproxy "*" "http://127.0.0.1:9201/_cluster/health?pretty"` | `status` 为 `green` 或 `yellow`（单节点为 yellow 正常）；`red` 时先排查 ES |
| ES 目标索引 | `curl.exe -s --noproxy "*" "http://127.0.0.1:9201/_cat/indices?v"` | 默认索引 `spring-ai-document-index`。不存在：后端启动时会自动创建（1024 维）。已存在：用 `GET /spring-ai-document-index/_mapping` 确认 `embedding.dims` 为 1024；里面已经有数据时问用户是在原索引上追加，还是改用新索引名（设置 `ELASTICSEARCH_INDEX_NAME` / `ES_INDEX`） |
| Ollama | `ollama --version`；`ollama list` | 有 `qwen3-embedding:0.6b`，没有就 `ollama pull qwen3-embedding:0.6b`（约 640 MB） |
| Embedding 接口 | `curl.exe -s --noproxy "*" http://127.0.0.1:11434/v1/embeddings -H "Content-Type: application/json" -d '{\"model\":\"qwen3-embedding:0.6b\",\"input\":[\"测试\"]}'` | 返回 1024 维向量 |
| 端口 | `Get-NetTCPConnection -State Listen -LocalPort 8065,11434,11435` | 8065（后端）空闲或就是用户已启动的后端；11434 是 Ollama；11435 在第 5 步临时使用，需空闲 |
| 磁盘 | | 三档库共约 2 GB；向量缓存约 140 MB、3.5 万个小文件 |

## 2. 生成测试库（MySQL）

数据由 `tools/dataset-gen` 按固定随机种子生成，每次结果相同。

1. 先查哪些库已经存在：`SHOW DATABASES LIKE 'enterprise_dw%'`。**`build_all.py` 会 DROP 并重建同名库**，已存在的库要问用户是否重建。
2. MySQL 账号不是 `root` / `root` 时，设置 `$env:DATASET_DB_PASSWORD`，或修改 `tools/dataset-gen/config/m0.yaml`、`config/s2-base.yaml` 里的 `db` 段。
3. 执行（全部约 3 分钟；只要部分档位就写档位名）：

   ```powershell
   cd tools/dataset-gen
   python build_all.py                      # m0 + s2-small + s2-medium + s2-large
   python build_all.py s2-small s2-large    # 只生成部分档位
   ```

4. 预期：每档最后的 `[validate]` 输出 `consistency violations: 0`、`layer checks: N/N ok`、`questions: 72/72 ok`（m0 是 `10/10`）。表数核对：

   ```sql
   SELECT table_schema, COUNT(*) FROM information_schema.tables
   WHERE table_schema LIKE 'enterprise_dw%' AND table_type = 'BASE TABLE' GROUP BY table_schema;
   ```

   | 库 | 表 | 列 |
   |---|---|---|
   | `enterprise_dw` | 44 | 349 |
   | `enterprise_dw_s` | 116 | 766 |
   | `enterprise_dw_m` | 558 | 3,101 |
   | `enterprise_dw_l` | 3,298 | 20,806 |

## 3. 准备后端元数据库 `saa_data_agent`

1. 检查是否已存在：`SHOW DATABASES LIKE 'saa_data_agent'`。已存在且有数据时不要重建，直接进入第 4 步（脚本是幂等的，已有的模型、数据源、知识会跳过）。
2. 不存在时创建并导入表结构和示例数据（示例数据里有智能体 1，后面的导入都挂在它下面）：

   ```powershell
   mysql -uroot -proot -e "CREATE DATABASE saa_data_agent DEFAULT CHARACTER SET utf8mb4"
   Get-Content data-agent-management/src/main/resources/sql/schema.sql -Raw -Encoding utf8 | mysql -uroot -proot --default-character-set=utf8mb4 saa_data_agent
   Get-Content data-agent-management/src/main/resources/sql/data.sql -Raw -Encoding utf8 | mysql -uroot -proot --default-character-set=utf8mb4 saa_data_agent
   ```

   预期：`SELECT id, name FROM agent` 有 id 1。

## 4. 启动后端

默认 profile 是 `local`（`application-local.yml`）：MySQL `127.0.0.1:3306` 的 `saa_data_agent`（root / root），ES `http://127.0.0.1:9201`，索引 `spring-ai-document-index`。不同的地方用环境变量覆盖：

| 环境变量 | 作用 |
|---|---|
| `DATA_AGENT_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD` | 元数据库连接 |
| `ELASTICSEARCH_URIS` | ES 地址 |
| `ELASTICSEARCH_INDEX_NAME` | 索引名 |
| `SERVER_PORT` | 后端端口（默认 8065） |

用户在 IDEA 里运行时，请他在 Run Configuration 里设置这些环境变量，**不要改 active profile**。命令行启动（后台运行，日志写到文件）：

```powershell
.\mvnw.cmd -B -q -pl data-agent-management package -DskipTests "-Djacoco.skip=true"     # 约 2 分钟
Start-Process cmd.exe -ArgumentList "/c","java -jar data-agent-management\target\spring-ai-alibaba-data-agent-management-1.0.0-SNAPSHOT.jar > %TEMP%\data-agent.log 2>&1" -WindowStyle Hidden
```

约 15 秒后查看日志，预期有 `profile is active: "local"` 和 `Started DataAgentApplication`。此时出现 `No active EMBEDDING model configured` 的警告是正常的，第 6 步会配置。

## 5. （可选）用已有的向量缓存

没有缓存也能导入，只是要用 Ollama 现算全部向量（见第 6 步的耗时表）。

**缓存从哪来**：向量缓存不在仓库里，也不公开发布。只有用户自己之前跑过评测（或导入过）时才有，位于 `target/` 下。先问用户有没有；没有就跳过本节，直接做第 6 步。有的话确认目录结构为：

```
<缓存根目录>/qwen3-embedding_0.6b/<两位十六进制>/<64 位十六进制>.bin
```

默认位置是 `data-agent-management/target/embedding-cache/`（评测程序也读写这里）。注意 `mvn clean` 会删掉 `target/`，建议把缓存放在仓库外，启动代理时用 `--cache-dir` 指定。

**原理**：`tools/seed/embedding_cache_proxy.py` 是一个 OpenAI 兼容的 Embedding 代理。后端照常请求 `/v1/embeddings`，代理先查缓存（key 是 SHA-256(模型名 + 换行 + 文本)，与评测程序的缓存格式相同），没命中的才转发给 Ollama，并写回缓存。

**为什么要占用 11434 端口**：后端不允许修改已激活 Embedding 模型的地址（换地址会被当成换了向量空间，直接报错）。所以让代理临时顶替 Ollama 的地址 `127.0.0.1:11434`，Ollama 改到 11435 运行；后端的模型配置始终是 11434，导入完成后恢复原样，后端不受影响。

步骤（先征得用户同意停止 Ollama）：

```powershell
# 1. 停掉当前的 Ollama（Windows 托盘程序；Linux 上是 systemctl stop ollama）
Get-Process "ollama app","ollama" -ErrorAction SilentlyContinue | Stop-Process
# 2. Ollama 改在 11435 运行
Start-Process cmd.exe -ArgumentList "/c","set OLLAMA_HOST=127.0.0.1:11435&& ollama serve > %TEMP%\ollama-11435.log 2>&1" -WindowStyle Hidden
# 3. 代理占用 11434，转发到 11435
Start-Process cmd.exe -ArgumentList "/c","python tools\seed\embedding_cache_proxy.py --port 11434 --upstream http://127.0.0.1:11435 --cache-dir <缓存根目录> > %TEMP%\embedding-proxy.log 2>&1" -WindowStyle Hidden
```

检查：`curl.exe -s --noproxy "*" http://127.0.0.1:11434/stats` 返回 `{"hits": 0, "misses": 0}`；第 1 节"Embedding 接口"那条命令仍能返回向量（之后 `misses` 变成 1）。

## 6. 导入数据源和知识

脚本 `tools/seed/seed_dataagent.py` 通过后端 REST 接口完成导入，各步骤可单独执行，重复执行会跳过已有的数据。

先和用户确定给智能体绑定哪一档（一个智能体同一时间只有一个当前数据源）：默认 `enterprise_dw_l`（评测和本地配置都按它）；只想快速试用选 `enterprise_dw_s`。

```powershell
$env:PYTHONIOENCODING = "utf-8"
$env:DATA_AGENT_SCHEMA = "enterprise_dw_l"
$env:MYSQL_CLI = "C:\path\to\mysql.exe"            # mysql 已在 PATH 里可不设
# 地址或账号与默认值不同时再设：DATA_AGENT_BASE、MYSQL_USER、MYSQL_PASSWORD、ES_URL、ES_INDEX
python tools/seed/seed_dataagent.py embedding datasource bind
python tools/seed/seed_dataagent.py init
python tools/seed/seed_dataagent.py business knowledge wait verify
```

各步骤的预期：

| 步骤 | 预期输出 |
|---|---|
| `embedding` | `test: {'success': True, ...}`，然后激活成功 |
| `datasource` | `test: {'success': True, 'message': '连接测试成功' ...}` |
| `bind` | `tables in datasource:` 与第 2 步表数一致，`select tables: ... 更新成功` |
| `init` | `init: succeeded`。初始化在后台执行，脚本每 10 秒打印一次进度；large 档可能持续数分钟到半小时。中途中断脚本不影响后台任务，重新执行 `init` 会接着等同一个任务 |
| `business` | `business knowledge added: 59`（与示例数据里重名的 1 条会跳过） |
| `knowledge` | 提交 1,071 条，后端异步向量化 |
| `wait` | 最终 `knowledge embedding finished`；示例数据里的几条 PENDING 记录由后端定时任务处理，最多再等 5 分钟 |
| `verify` | 见下表 |

耗时：

| 场景 | schema 初始化 | 知识导入 + 向量化 |
|---|---|---|
| small 档 + 缓存（已实测） | 不到 1 秒（882 个文档） | 约 3 分钟（大部分时间在等示例数据的定时任务） |
| large 档 + 缓存 | 未实测，预计 5～10 分钟（24,104 个文档，主要耗在写 ES） | 约 3 分钟 |
| large 档、无缓存 | 25～35 分钟（Ollama 用 GPU 时约 31 ms/条，CPU 更慢） | 再加约 2 分钟 |

`verify` 的预期（`datasourceId=` 那一行 = 表数 + 列数）：

| 档位 | table | column | businessTerm | agentKnowledge |
|---|---|---|---|---|
| small | 116 | 766 | ≥ 60 | ≥ 2,911 |
| medium | 558 | 3,101 | ≥ 60 | ≥ 2,911 |
| large | 3,298 | 20,806 | ≥ 60 | ≥ 2,911 |

businessTerm 和 agentKnowledge 会比 60 / 2,911 多几个，多出来的是示例数据（`data.sql`）里的知识；agentKnowledge 统计的是分块数，不是知识条数。ES 里已经有其他数据源的数据时，table / column 总数会更大，以 `datasourceId=` 那一行为准。MySQL 知识状态应全部是 `COMPLETED`。

用了缓存时，再看 `curl.exe -s --noproxy "*" http://127.0.0.1:11434/stats`：`misses` 应只有个位数到几十（连接测试文本、示例数据等）。如果 `misses` 很大，说明缓存目录或模型名不对，告诉用户，不要继续默默地现算。

## 7. 收尾

1. 用了缓存代理时恢复 Ollama：停止代理（11434）和 11435 上的 `ollama serve`，再按用户原来的方式启动 Ollama（Windows 托盘程序或 `ollama serve`；Linux 上 `systemctl start ollama`）。确认 `http://127.0.0.1:11434/v1/embeddings` 仍能返回向量。后端不需要改任何配置。
2. 重启后端，日志里应出现 `Datasource <id> already has all selected schema vectors, skipping initialization`，说明向量已经齐全，启动不会重新计算。
3. 提醒用户：
   - 不要在页面上点"初始化"，它会重新计算全部向量（large 档 25～35 分钟）；
   - 问数还需要在"模型配置"里添加并激活一个对话模型（需要用户自己的 API Key），本指南不涉及。

## 8. 故障排查

| 现象 | 原因 / 处理 |
|---|---|
| `Loading local data is disabled` | MySQL 没开 `local_infile`，见第 1 节 |
| `Too many open files`、large 档建表很慢 | 调大 `table_open_cache`、`table_definition_cache` |
| `bind` 选中的表少于 3,298 | 前端和表列表接口最多返回 2,000 张；脚本直接读 `information_schema`，用脚本绑定即可 |
| 模型连接测试 `NoSuchElementException` | Embedding 接口返回了空结果。检查 11434 上到底是谁（Ollama 还是代理），以及模型是否已 pull |
| 代理返回 502 | 上游 Ollama（11435）没起来，看 `%TEMP%\ollama-11435.log` |
| `Embedding model hot switch is unsafe` | 试图修改已激活 Embedding 模型的地址或模型名。不要改，按第 5 步的端口顶替方式做 |
| `init` 返回 `Schema初始化失败` | 看后端日志里 `SchemaServiceImpl` 附近的异常；常见是 Embedding 服务不可用或 ES 不可写 |
| 启动后又在重新初始化 schema | ES 地址或索引名和导入时不一致，或者导入没有完成；用 `verify` 核对 |
| ES 报 `too many clauses` | 旧版本代码的问题，已修复；请用户先 `git pull` |
| ES 磁盘水位导致索引只读（`index read-only / allow delete`） | ES 所在磁盘空间不足，清理磁盘后解除只读；需用户确认 |
