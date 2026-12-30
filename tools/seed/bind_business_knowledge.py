#!/usr/bin/env python3
"""把升级前未绑定数据源（datasource_id IS NULL）的业务知识绑定到电商智能体。

同时修改 MySQL 和 Elasticsearch 向量 metadata：
  - MySQL: business_knowledge.agent_id = 目标智能体，datasource_id = 目标数据源
  - ES:    对应 businessTerm 文档的 metadata.agentId / metadata.datasourceId / metadata.recall

默认目标智能体为 1（电商订单分析智能体），目标数据源取该智能体当前启用的数据源
（没有启用项时取关联数据源中 id 最小的）。可用环境变量覆盖：
  BIND_AGENT_ID (1)  BIND_DATASOURCE_ID  MYSQL_DATABASE (saa_data_agent)
  DATA_AGENT_DEPLOY_MODE (auto)：auto 时存在 deploy/.env 就用 docker compose 内的 mysql / ES，否则直连
  MYSQL_HOST/PORT/USER/PASSWORD/CLI、ES_URL/ES_INDEX 同 seed_dataagent.py

用法：python tools/seed/bind_business_knowledge.py
"""
import json
import os
import subprocess
import sys
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
DEPLOY_DIR = REPO / "deploy"
ENV_FILE = DEPLOY_DIR / ".env"


def load_env():
    if ENV_FILE.exists():
        for line in ENV_FILE.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, value = line.split("=", 1)
                os.environ.setdefault(key.strip(), value.strip())


load_env()

MODE = os.environ.get("DATA_AGENT_DEPLOY_MODE", "auto")
USE_DOCKER = MODE == "docker" or (MODE == "auto" and ENV_FILE.exists())
AGENT_ID = int(os.environ.get("BIND_AGENT_ID", "1"))
TARGET_DS = os.environ.get("BIND_DATASOURCE_ID")
MYSQL_HOST = os.environ.get("MYSQL_HOST", "127.0.0.1")
MYSQL_PORT = int(os.environ.get("MYSQL_PORT", "3306"))
MYSQL_USER = os.environ.get("MYSQL_USER", "root")
MYSQL_PASSWORD = os.environ.get("MYSQL_PASSWORD", "root")
MYSQL_CLI = os.environ.get("MYSQL_CLI", "mysql")
DATA_AGENT_DB = os.environ.get("MYSQL_DATABASE", os.environ.get("DATA_AGENT_DB", "saa_data_agent"))
ES_URL = os.environ.get("ES_URL", "http://127.0.0.1:9201").rstrip("/")
ES_INDEX = os.environ.get("ES_INDEX", "spring-ai-document-index")
NO_PROXY = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def mysql(sql, db=None):
    """执行 SQL，返回按行、按制表符拆开的结果。"""
    if USE_DOCKER:
        args = ["-e", sql] + ([db] if db else [])
        cmd = ["docker", "compose", "exec", "-T", "mysql", "sh", "-c",
               'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot --default-character-set=utf8mb4 -N -B "$@"',
               "sh"] + args
        p = subprocess.run(cmd, cwd=DEPLOY_DIR, capture_output=True, text=True, encoding="utf-8")
        errors = [line for line in p.stderr.splitlines() if "password on the command line" not in line]
        if p.returncode != 0 or errors:
            raise RuntimeError("mysql failed: " + "\n".join(errors or [p.stderr.strip()]))
        return [line.split("\t") for line in p.stdout.splitlines() if line]

    cmd = [MYSQL_CLI, "-h", MYSQL_HOST, "-P", str(MYSQL_PORT), "-u", MYSQL_USER, f"-p{MYSQL_PASSWORD}",
           "--default-character-set=utf8mb4", "-N", "-B"] + ([db] if db else []) + ["-e", sql]
    p = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    errors = [line for line in p.stderr.splitlines() if "password on the command line" not in line]
    if p.returncode != 0 or errors:
        raise RuntimeError("mysql failed: " + "\n".join(errors or [p.stderr.strip()]))
    return [line.split("\t") for line in p.stdout.splitlines() if line]


def es_post(path, body):
    payload = json.dumps(body).encode("utf-8")
    if USE_DOCKER:
        cmd = ["docker", "compose", "exec", "-T", "elasticsearch", "curl", "-fsS", "-X", "POST",
               f"http://127.0.0.1:9200/{ES_INDEX}/{path}", "-H", "Content-Type: application/json", "-d", "@-"]
        p = subprocess.run(cmd, cwd=DEPLOY_DIR, input=payload, capture_output=True)
        if p.returncode != 0:
            raise RuntimeError("ES request failed: " + p.stderr.decode("utf-8", "replace"))
        return json.loads(p.stdout.decode("utf-8"))

    req = urllib.request.Request(f"{ES_URL}/{ES_INDEX}/{path}", data=payload, method="POST")
    req.add_header("Content-Type", "application/json")
    with NO_PROXY.open(req, timeout=60) as resp:
        return json.loads(resp.read().decode("utf-8"))


def resolve_target_datasource():
    if TARGET_DS:
        ds_id = int(TARGET_DS)
        rows = mysql(f"SELECT COUNT(*) FROM agent_datasource WHERE agent_id = {AGENT_ID} AND datasource_id = {ds_id}",
                     DATA_AGENT_DB)
        if not rows or int(rows[0][0]) == 0:
            raise RuntimeError(f"datasource {ds_id} is not associated with agent {AGENT_ID}")
        return ds_id
    rows = mysql(f"SELECT datasource_id FROM agent_datasource WHERE agent_id = {AGENT_ID} "
                 "ORDER BY is_active DESC, datasource_id ASC LIMIT 1", DATA_AGENT_DB)
    if not rows:
        raise RuntimeError(f"agent {AGENT_ID} has no associated datasource")
    return int(rows[0][0])


def main():
    datasource_id = resolve_target_datasource()
    legacy = mysql("SELECT id, COALESCE(is_recall, 1) FROM business_knowledge "
                   "WHERE datasource_id IS NULL ORDER BY id", DATA_AGENT_DB)
    if not legacy:
        print("no unbound business_knowledge rows (datasource_id IS NULL); nothing to do")
        return

    by_recall = {}
    ids = []
    for row in legacy:
        knowledge_id = int(row[0])
        by_recall.setdefault(int(row[1]), []).append(knowledge_id)
        ids.append(knowledge_id)

    # 先改向量 metadata，再改 MySQL：ES 失败时数据库仍保留 NULL 标记，修复后可直接重跑
    es_updated = 0
    for recall, recall_ids in by_recall.items():
        result = es_post("_update_by_query?conflicts=proceed&refresh=true", {
            "query": {"bool": {"filter": [
                {"match": {"metadata.vectorType": "businessTerm"}},
                {"terms": {"metadata.businessTermId": recall_ids}},
            ]}},
            "script": {
                "source": "ctx._source.metadata.agentId = params.agentId; "
                          "ctx._source.metadata.datasourceId = params.datasourceId; "
                          "ctx._source.metadata.recall = params.recall;",
                "lang": "painless",
                "params": {"agentId": str(AGENT_ID), "datasourceId": str(datasource_id),
                           "recall": recall == 1},
            },
        })
        es_updated += result.get("updated", 0)

    id_list = ",".join(str(i) for i in ids)
    mysql(f"UPDATE business_knowledge SET agent_id = {AGENT_ID}, datasource_id = {datasource_id} "
          f"WHERE id IN ({id_list}) AND datasource_id IS NULL", DATA_AGENT_DB)

    remaining = mysql("SELECT COUNT(*) FROM business_knowledge WHERE datasource_id IS NULL", DATA_AGENT_DB)[0][0]
    print(f"bound {len(ids)} business_knowledge rows to agent {AGENT_ID}, datasource {datasource_id}")
    print(f"ES businessTerm documents updated: {es_updated}")
    print(f"remaining unbound rows: {remaining}")


if __name__ == "__main__":
    try:
        main()
    except Exception as e:
        print("ERROR:", e, file=sys.stderr)
        sys.exit(1)
