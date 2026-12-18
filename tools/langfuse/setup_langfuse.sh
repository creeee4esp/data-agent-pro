#!/usr/bin/env bash
# Copyright 2024-2026 the original author or authors.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# 自部署 Langfuse（官方 docker-compose），供 DataAgent 本地或单机服务器使用。
#
# 做的事：下载官方 docker-compose.yml → 把所有端口改成只绑定 127.0.0.1、网页端口改为 LF_WEB_PORT →
# 生成随机密码和启动时自动创建的组织 / 项目 / API Key / 登录账号（.env，已存在则不覆盖）→
# 逐个拉取镜像 → 启动 → 等待健康检查通过。
#
# 用法：bash setup_langfuse.sh [--dir DIR] [--port 3001] [--no-start]
#   --dir       安装目录，默认 ~/langfuse
#   --port      网页端口，默认 3001（3000 常被前端开发服务器占用）
#   --no-start  只生成文件并校验配置，不拉镜像、不启动
# 需要代理时先 export https_proxy=...（下载 compose 文件用）；镜像拉取走 Docker 守护进程自己的代理配置。
set -euo pipefail

DIR="$HOME/langfuse"
PORT=3001
START=1
while [ $# -gt 0 ]; do
  case "$1" in
    --dir) DIR="$2"; shift 2 ;;
    --port) PORT="$2"; shift 2 ;;
    --no-start) START=0; shift ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
done

command -v docker >/dev/null || { echo "docker not found" >&2; exit 1; }
docker compose version >/dev/null || { echo "docker compose plugin not found" >&2; exit 1; }
command -v openssl >/dev/null || { echo "openssl not found" >&2; exit 1; }

mkdir -p "$DIR" && cd "$DIR"
COMPOSE_URL="https://raw.githubusercontent.com/langfuse/langfuse/main/docker-compose.yml"
if [ ! -f docker-compose.official.yml ]; then
  curl -fsS --max-time 60 -o docker-compose.official.yml "$COMPOSE_URL"
fi

# 端口只绑定本机；网页端口改为 $PORT。官方文件里没有前缀的三个端口：web 3000、minio 9090、ai-gateway 3031
sed -e "s#^      - 3000:3000\$#      - 127.0.0.1:${PORT}:3000#" \
    -e 's#^      - 9090:9000$#      - 127.0.0.1:9090:9000#' \
    -e 's#^      - ${LANGFUSE_AI_GATEWAY_PORT:-3031}:${LANGFUSE_AI_GATEWAY_PORT:-3031}$#      - 127.0.0.1:${LANGFUSE_AI_GATEWAY_PORT:-3031}:${LANGFUSE_AI_GATEWAY_PORT:-3031}#' \
    docker-compose.official.yml > docker-compose.yml
if grep -nE '^      - [0-9$][^ ]*:' docker-compose.yml | grep -v -- '- 127.0.0.1:'; then
  echo "some ports are still bound to all interfaces (official compose file changed?), check the lines above" >&2
  exit 1
fi

r() { openssl rand -hex "$1"; }
if [ ! -f .env ]; then
  cat > .env <<EOF
# 本机 Langfuse。密码随机生成，不要提交到任何仓库
NEXTAUTH_URL=http://localhost:${PORT}
NEXTAUTH_SECRET=$(r 32)
SALT=$(r 16)
ENCRYPTION_KEY=$(r 32)
POSTGRES_PASSWORD=$(r 16)
DATABASE_URL=postgresql://postgres:\${POSTGRES_PASSWORD}@postgres:5432/postgres
CLICKHOUSE_PASSWORD=$(r 16)
REDIS_AUTH=$(r 16)
MINIO_ROOT_PASSWORD=$(r 16)
LANGFUSE_S3_EVENT_UPLOAD_SECRET_ACCESS_KEY=\${MINIO_ROOT_PASSWORD}
LANGFUSE_S3_MEDIA_UPLOAD_SECRET_ACCESS_KEY=\${MINIO_ROOT_PASSWORD}
LANGFUSE_S3_BATCH_EXPORT_SECRET_ACCESS_KEY=\${MINIO_ROOT_PASSWORD}
# 启动时自动创建组织、项目、API Key 和登录账号
LANGFUSE_INIT_ORG_ID=data-agent-org
LANGFUSE_INIT_ORG_NAME=DataAgent
LANGFUSE_INIT_PROJECT_ID=data-agent
LANGFUSE_INIT_PROJECT_NAME=data-agent
LANGFUSE_INIT_PROJECT_PUBLIC_KEY=pk-lf-$(r 12)
LANGFUSE_INIT_PROJECT_SECRET_KEY=sk-lf-$(r 16)
LANGFUSE_INIT_USER_EMAIL=admin@local.dev
LANGFUSE_INIT_USER_NAME=admin
LANGFUSE_INIT_USER_PASSWORD=$(r 8)
EOF
  chmod 600 .env
  echo "generated $DIR/.env"
else
  echo "keeping existing $DIR/.env"
fi

docker compose config --quiet
echo "compose config OK"
[ "$START" = 1 ] || { echo "--no-start: files generated in $DIR"; exit 0; }

# 逐个拉取：在非交互环境里 docker compose pull 曾出现长时间无输出也不前进的情况
for img in $(docker compose config --images); do
  echo "pull $img"
  docker pull -q "$img"
done

docker compose up -d
for i in $(seq 1 60); do
  if curl -fsS --noproxy '*' --max-time 3 "http://127.0.0.1:${PORT}/api/public/health" >/dev/null 2>&1; then
    echo "Langfuse is up: http://localhost:${PORT}  ($(curl -fsS --noproxy '*' "http://127.0.0.1:${PORT}/api/public/health"))"
    echo "credentials and API keys: grep LANGFUSE_INIT_ $DIR/.env"
    exit 0
  fi
  sleep 5
done
echo "Langfuse did not become healthy in 5 minutes; check: docker compose -f $DIR/docker-compose.yml logs langfuse-web" >&2
exit 1
