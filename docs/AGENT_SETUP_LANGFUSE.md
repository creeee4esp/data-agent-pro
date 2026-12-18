# 搭建 Langfuse 并接入 DataAgent（给 AI 助手的操作指南）

本文写给帮用户搭环境的 AI 编程助手。用户可以直接说"按 `docs/AGENT_SETUP_LANGFUSE.md` 帮我搭 Langfuse"。

完成后的状态：

- 在 WSL2 或一台 Linux 服务器上，用 Docker 跑着自部署的 Langfuse v4（7 个容器），网页在 `http://localhost:3001`；
- 启动时已自动建好组织 `DataAgent`、项目 `data-agent`、一对 API Key 和一个登录账号；
- DataAgent 后端把 trace 发到这个 Langfuse：每次提问一条 trace，节点是 span，每次模型调用是带 token 的 generation；
- （可选）项目里有一个"DataAgent 概览"看板。

已验证的环境：Windows 11 + WSL2 Ubuntu 24.04，Docker Engine 29.1.3，Docker Compose 2.40.3，Langfuse 4.101.0。

## 0. 助手须知

- **以下操作必须先征得用户同意**：停止或删除用户已有的容器；`docker compose down -v`（会删除 Langfuse 的全部数据）；修改 Docker 守护进程配置（比如代理）；在服务器上开放端口。
- 不要把 `.env` 里的密码和 secret key 写进仓库里会被提交的文件。只能写进被 git 忽略的 `data-agent-management/config/application-local.yml`，或者用环境变量。
- 拉镜像要几分钟。耗时步骤先告诉用户预计时间；长时间运行的命令放到后台，日志写到文件，再用单独的短命令查看。
- 访问本机服务时绕过 HTTP 代理：curl 加 `--noproxy '*'`。
- 下文的 bash 命令在 WSL 或 Linux 里执行；从 Windows 侧调用时可以用 `wsl -e bash 脚本.sh`。

## 1. 预检

| 项目 | 检查命令 | 要求 / 处理 |
|---|---|---|
| 运行位置 | Windows 上：`wsl -l -v` | 用 WSL2（VERSION 为 2）。Langfuse 只在 WSL 或 Linux 里跑，不要装在 Windows 原生 Docker 以外的地方 |
| Docker | `docker version` | Server 部分有输出，说明守护进程在运行 |
| Compose | `docker compose version` | v2 插件（`docker compose`，不是旧的 `docker-compose`） |
| 资源 | `free -h`、`nproc`、`df -h /` | 镜像约 4.4 GB；ClickHouse 要占几 GB 内存。已验证的机器有 15 GB 内存、8 核，空闲越多越好。不足时告诉用户 |
| Docker 拉镜像的代理 | `systemctl show --property=Environment docker` | 公司网络需要 `HTTP_PROXY` / `HTTPS_PROXY`。没有的话问用户代理地址，征得同意后配置（`/etc/systemd/system/docker.service.d/http-proxy.conf`，再 `systemctl daemon-reload && systemctl restart docker`） |
| 下载 compose 文件的代理 | `curl -sS -o /dev/null -w '%{http_code}\n' https://raw.githubusercontent.com/langfuse/langfuse/main/docker-compose.yml` | 返回 200。不通时 `export https_proxy=...` 再试 |
| 镜像仓库 | `curl -sS -o /dev/null -w '%{http_code}\n' https://docker.langfuse.com/v2/` | 返回 307 或 401 都说明能连上 |
| 端口 | WSL 里 `ss -ltn`；Windows 上 `Get-NetTCPConnection -State Listen -LocalPort 3001,3030,3031,5432,6379,8123,9000,9090,9091` | 都应空闲。3000 常被前端 `nuxt dev` 占用，所以网页用 3001；已有服务占用了其他端口时，告诉用户，再决定改哪个 |
| 已有容器 | `docker ps -a` | 记下来，后面不要动它们 |

## 2. 部署

用仓库里的脚本 `tools/langfuse/setup_langfuse.sh`，它会：

1. 下载官方 `docker-compose.yml`，保存为 `docker-compose.official.yml`；
2. 生成 `docker-compose.yml`：**所有端口只绑定 `127.0.0.1`**，网页端口改成 `--port`（默认 3001）。改完会检查，还有绑定到所有网卡的端口就退出；
3. 生成 `.env`（权限 600）：随机密码，以及 `LANGFUSE_INIT_*`，用于启动时自动建组织、项目、API Key 和账号。**`.env` 已存在时不覆盖**；
4. 逐个 `docker pull` 镜像。之前实测在非交互环境里 `docker compose pull` 会长时间没有输出、也不前进，所以改成逐个拉；
5. `docker compose up -d`，然后等健康检查通过，最多等 5 分钟。

```bash
# 公司网络：下载 compose 文件需要代理（镜像拉取走 Docker 守护进程的代理）
export https_proxy=http://代理地址:端口
# 先只生成文件、校验配置
bash tools/langfuse/setup_langfuse.sh --dir ~/langfuse --port 3001 --no-start
# 再正式拉镜像并启动（约 5～10 分钟，放后台）
nohup bash tools/langfuse/setup_langfuse.sh --dir ~/langfuse --port 3001 > ~/langfuse/setup.log 2>&1 &
tail -f ~/langfuse/setup.log
```

预期最后一行：`Langfuse is up: http://localhost:3001  ({"status":"OK","version":"4.x.x"})`。

登录账号和 API Key：`grep LANGFUSE_INIT_ ~/langfuse/.env`。

- 网页登录：`LANGFUSE_INIT_USER_EMAIL` / `LANGFUSE_INIT_USER_PASSWORD`
- 上报用的 key：`LANGFUSE_INIT_PROJECT_PUBLIC_KEY` / `LANGFUSE_INIT_PROJECT_SECRET_KEY`

把账号密码告诉用户，提醒他这些只用于本机，不要提交。

## 3. 验证 Langfuse 本身

```bash
cd ~/langfuse
PK=$(grep '^LANGFUSE_INIT_PROJECT_PUBLIC_KEY=' .env | cut -d= -f2)
SK=$(grep '^LANGFUSE_INIT_PROJECT_SECRET_KEY=' .env | cut -d= -f2)
# key 正确：返回项目 data-agent
curl -s --noproxy '*' -u "$PK:$SK" http://localhost:3001/api/public/projects
# OTLP 接收：返回 200
curl -s --noproxy '*' -o /dev/null -w '%{http_code}\n' -u "$PK:$SK" -H 'Content-Type: application/json' \
  -d '{"resourceSpans":[{"resource":{"attributes":[{"key":"service.name","value":{"stringValue":"smoke"}}]},"scopeSpans":[{"scope":{"name":"smoke"},"spans":[{"traceId":"5b8efff798038103d269b633813fc60c","spanId":"eee19b7ec3c1b174","name":"smoke-test","kind":1,"startTimeUnixNano":"1797496800000000000","endTimeUnixNano":"1797496801000000000"}]}]}]}' \
  http://localhost:3001/api/public/otel/v1/traces
```

在 Windows 上运行后端时，还要确认 Windows 能访问 WSL 里的端口：在 PowerShell 里执行 `curl.exe -s --noproxy "*" http://localhost:3001/api/public/health`，应返回 `{"status":"OK",...}`。访问不到的话，说明 WSL 的 localhost 转发没有生效，改用 WSL 的 IP（`wsl hostname -I`），并告诉用户。

## 4. 接入 DataAgent

**配置**：本地 profile `application-local.yml` 里已经写好：

```yaml
spring.ai.alibaba.data-agent.langfuse:
  enabled: ${LANGFUSE_ENABLED:true}
  host: ${LANGFUSE_HOST:http://localhost:3001}
```

key 不放在这里。写进**被 git 忽略**的 `data-agent-management/config/application-local.yml`。Spring Boot 会自动读取工作目录下 `config/` 里的同名配置，并和包里的配置合并：

```yaml
# 本机专用，不提交（已在 .gitignore 中忽略）。key 来自 ~/langfuse/.env
spring:
  ai:
    alibaba:
      data-agent:
        langfuse:
          public-key: pk-lf-...
          secret-key: sk-lf-...
```

要求后端的**工作目录是 `data-agent-management`**（IDEA 的运行配置里看 Working directory）。工作目录不同的话，这个文件要放在实际工作目录下的 `config/` 里，或者改用环境变量 `LANGFUSE_PUBLIC_KEY`、`LANGFUSE_SECRET_KEY`。Langfuse 地址或端口不同时，设 `LANGFUSE_HOST`。暂时不想上报，设 `LANGFUSE_ENABLED=false`。

**验证**：

1. 重启后端，日志里有 `OpenTelemetry initialized with Langfuse OTLP HTTP exporter`；
2. 让用户在前端问一个问题（会调用他配置的对话模型，产生费用）；
3. 几秒后检查数据是否到了。v4 默认关闭了旧的查询接口（`/api/public/traces` 等会返回 "events_only mode"），所以直接查 ClickHouse：

```bash
cd ~/langfuse
P=$(grep '^CLICKHOUSE_PASSWORD=' .env | cut -d= -f2)
docker compose exec -T clickhouse clickhouse-client --user clickhouse --password "$P" -q "
SELECT trace_id, min(start_time) AS st, count() AS spans, countIf(name='llm') AS llm_calls,
       sumIf(usage_details['total'], type='GENERATION') AS tokens, anyIf(provided_model_name, name='llm') AS model
FROM events_core WHERE service_name='data-agent' GROUP BY trace_id ORDER BY st DESC LIMIT 5"
```

预期：最新一条有 20 多个 span、10 个左右 `llm_calls`、tokens 不为 0、model 是用户配置的模型名。实测一次提问是 25 个 span、10 次模型调用、75,357 token。

## 5. （可选）建"DataAgent 概览"看板

Langfuse 自部署版不会预置看板。仓库里的 `tools/langfuse/create_dashboard.py` 通过 Langfuse 自带的 MCP 接口（`/api/public/mcp`，用项目 API Key 认证），建一个包含 11 个组件的看板：

- 说明；
- 提问次数、token 合计、模型调用次数、费用合计；
- token 趋势、提问耗时；
- 各节点耗时 P95、各节点执行次数；
- 出错的步骤；
- 按模型统计 token。

```bash
export LF_PK=pk-lf-... LF_SK=sk-lf-...      # 来自 ~/langfuse/.env
python tools/langfuse/create_dashboard.py --dry-run   # 只校验查询
python tools/langfuse/create_dashboard.py             # 写入
```

**重复运行会再建一个看板**。运行前先问用户；已经有了就不要再建。

## 6. 服务器部署的差异

| 项目 | 做法 |
|---|---|
| 访问方式 | 端口保持只绑定 `127.0.0.1`。对外用 Nginx 等反向代理加 HTTPS，或者让用户用 SSH 隧道（`ssh -L 3001:127.0.0.1:3001 服务器`）。不要把 5432、6379、8123、9000 等端口暴露出去 |
| `NEXTAUTH_URL` | 改成用户实际访问的地址（比如 `https://langfuse.example.com`），改完 `docker compose up -d` |
| 账号 | 首次登录后让用户修改密码；需要关闭注册的话，按 Langfuse 文档配置 |
| 后端地址 | DataAgent 后端设 `LANGFUSE_HOST` 为后端能访问到的地址 |
| 备份 | 数据在 Docker volume 里（Postgres、ClickHouse、MinIO），按服务器的备份方案处理 |

## 7. 日常运维（在 `~/langfuse` 目录下）

| 操作 | 命令 |
|---|---|
| 查看状态 | `docker compose ps` |
| 看日志 | `docker compose logs -f langfuse-web`（接收数据有问题时也看 `langfuse-worker`） |
| 停止 / 启动 | `docker compose stop` / `docker compose up -d`。容器设了 `restart: always`，WSL 或机器重启后会自动起来 |
| 升级 | 先告诉用户：`for img in $(docker compose config --images); do docker pull -q "$img"; done && docker compose up -d` |
| 卸载（保留数据） | `docker compose down` |
| 卸载并删除全部数据 | `docker compose down -v`，**必须先征得用户同意** |

## 8. 故障排查

| 现象 | 原因 / 处理 |
|---|---|
| `docker compose pull` 很久没有输出 | 脚本已改为逐个 `docker pull`；单独拉一个镜像试试，看是不是代理问题 |
| 后端日志里有发送失败（connection refused 或 timeout） | Langfuse 没启动，或者 Windows 访问不到 WSL 端口，见第 3 节 |
| 401 | key 不对，或者不是这个项目的 key |
| 404（`/api/public/otel/v1/traces`） | Langfuse 版本太旧，没有 OTLP 接口，用 v3 或以上版本 |
| `/api/public/traces`、`/api/public/metrics` 返回 "events_only mode" | v4 的正常行为，旧接口已关闭。统计用 `/api/public/v2/metrics`，或者直接查 ClickHouse |
| 后端正常，但 Langfuse 里没有数据 | span 每秒批量发送一次，等几秒；检查后端是不是真的读到了 key（工作目录、`config/` 文件），并查看后端日志里 `OtlpHttpSpanExporter` 的报错 |
| 节点下面没有 `llm`，token 也在节点上 | 后端代码还是旧版本。新版本里每次模型调用都由 `LlmTracingAdvisor` 记录 |
| 列表里有只包含 1 个 `llm` 的独立 trace | 这是不属于任何节点的模型调用（会话标题、上下文摘要、SQL 执行后选择展示方式等），属于已知情况 |
| 网页端口被占用 | 用 `--port` 换一个，同时改 `LANGFUSE_HOST`；已生成的 `.env` 里还要改 `NEXTAUTH_URL` |
