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

"""通过后端 REST 接口准备本地测试数据（不经过前端页面）。步骤可以单独执行，重复执行是幂等的。

步骤：
  embedding   新增并激活 Embedding 模型（OpenAI 兼容接口，默认本机 Ollama 的 qwen3-embedding:0.6b）
  datasource  新增 MySQL 数据源（测试库），并测试连接
  bind        绑定到智能体、设为当前数据源，勾选全部表
  init        初始化 schema：向量化全部表和列（large 档耗时长）
  business    导入业务知识 tools/dataset-gen/knowledge/business.jsonl
  knowledge   导入智能体知识：文档（父子分块）+ QA / FAQ（后端异步向量化）
  wait        等待知识向量化完成（MySQL 里没有 PENDING / PROCESSING）
  verify      打印 ES 各类文档数和 MySQL 知识状态

用法：python tools/seed/seed_dataagent.py embedding datasource bind init business knowledge wait verify

环境变量（括号内是默认值）：
  DATA_AGENT_BASE (http://127.0.0.1:8065)  DATA_AGENT_ID (1)  DATA_AGENT_SCHEMA (enterprise_dw_l)
  MYSQL_HOST (127.0.0.1)  MYSQL_PORT (3306)  MYSQL_USER (root)  MYSQL_PASSWORD (root)  MYSQL_CLI (mysql)
  DATA_AGENT_DB (saa_data_agent)  ES_URL (http://127.0.0.1:9201)  ES_INDEX (spring-ai-document-index)
  EMBEDDING_BASE_URL (http://127.0.0.1:11434)  EMBEDDING_MODEL (qwen3-embedding:0.6b)
"""
import json
import mimetypes
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
BASE = os.environ.get("DATA_AGENT_BASE", "http://127.0.0.1:8065")
AGENT_ID = int(os.environ.get("DATA_AGENT_ID", "1"))
SCHEMA = os.environ.get("DATA_AGENT_SCHEMA", "enterprise_dw_l")
MYSQL_HOST = os.environ.get("MYSQL_HOST", "127.0.0.1")
MYSQL_PORT = int(os.environ.get("MYSQL_PORT", "3306"))
MYSQL_USER = os.environ.get("MYSQL_USER", "root")
MYSQL_PASSWORD = os.environ.get("MYSQL_PASSWORD", "root")
MYSQL_CLI = os.environ.get("MYSQL_CLI", "mysql")
DATA_AGENT_DB = os.environ.get("DATA_AGENT_DB", "saa_data_agent")
ES_URL = os.environ.get("ES_URL", "http://127.0.0.1:9201").rstrip("/")
ES_INDEX = os.environ.get("ES_INDEX", "spring-ai-document-index")
EMBEDDING_BASE_URL = os.environ.get("EMBEDDING_BASE_URL", "http://127.0.0.1:11434")
EMBEDDING_MODEL = os.environ.get("EMBEDDING_MODEL", "qwen3-embedding:0.6b")
KNOWLEDGE_DIR = Path(os.environ.get("KNOWLEDGE_DIR", REPO / "tools" / "dataset-gen" / "knowledge"))

NO_PROXY = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def call(method, path, body=None, timeout=60, raw=None, content_type="application/json", base=None):
    data = raw if raw is not None else (json.dumps(body).encode("utf-8") if body is not None else None)
    req = urllib.request.Request((base or BASE) + path, data=data, method=method)
    if data is not None:
        req.add_header("Content-Type", content_type)
    try:
        with NO_PROXY.open(req, timeout=timeout) as resp:
            text = resp.read().decode("utf-8")
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"{method} {path} -> HTTP {e.code}: {e.read().decode('utf-8', 'replace')[:300]}")
    return json.loads(text) if text else None


def data_of(resp):
    return resp.get("data") if isinstance(resp, dict) and "success" in resp else resp


def mysql(sql, db=None):
    """执行 SQL，返回按行、按制表符拆开的结果。"""
    cmd = [MYSQL_CLI, "-h", MYSQL_HOST, "-P", str(MYSQL_PORT), "-u", MYSQL_USER, f"-p{MYSQL_PASSWORD}",
           "--default-character-set=utf8mb4", "-N", "-B"] + ([db] if db else []) + ["-e", sql]
    p = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    errors = [line for line in p.stderr.splitlines() if "password on the command line" not in line]
    if p.returncode != 0 or errors:
        raise RuntimeError("mysql failed: " + "\n".join(errors))
    return [line.split("\t") for line in p.stdout.splitlines() if line]


def step_embedding():
    def find():
        return [c for c in data_of(call("GET", "/api/model-config/list"))
                if c["modelType"] == "EMBEDDING" and c["modelName"] == EMBEDDING_MODEL
                and c["baseUrl"].rstrip("/") == EMBEDDING_BASE_URL.rstrip("/")]
    existing = find()
    if not existing:
        call("POST", "/api/model-config/add", {
            "provider": "ollama", "apiKey": "ollama", "baseUrl": EMBEDDING_BASE_URL, "modelName": EMBEDDING_MODEL,
            "modelType": "EMBEDDING", "embeddingsPath": "/v1/embeddings", "isActive": False})
        existing = find()
    model_id = existing[0]["id"]
    print("embedding model id", model_id, "test:", call("POST", f"/api/model-config/test/{model_id}", timeout=120))
    if not existing[0].get("isActive"):
        print("activate:", call("POST", f"/api/model-config/activate/{model_id}"))


def find_datasource():
    for ds in call("GET", "/api/datasource"):
        if ds.get("databaseName") == SCHEMA and ds.get("type") == "mysql":
            return ds
    return None


def step_datasource():
    ds = find_datasource()
    if ds is None:
        ds = call("POST", "/api/datasource", {
            "name": "测试库 " + SCHEMA, "type": "mysql", "host": MYSQL_HOST, "port": MYSQL_PORT,
            "databaseName": SCHEMA, "username": MYSQL_USER, "password": MYSQL_PASSWORD, "status": "active",
            "description": "dataset-gen 生成的合成数仓，本地测试用"})
    print("datasource id", ds["id"], "test:", call("POST", f"/api/datasource/{ds['id']}/test", timeout=60))


def step_bind():
    ds = find_datasource()
    if ds is None:
        raise RuntimeError("datasource not found, run the 'datasource' step first")
    print("bind:", data_of(call("POST", f"/api/agent/{AGENT_ID}/datasources/{ds['id']}")).get("isActive"))
    # 后端的表列表接口最多返回 2000 张，large 档有 3,298 张，所以直接从 information_schema 取全部表名
    names = [r[0] for r in mysql("SELECT table_name FROM information_schema.tables WHERE table_schema = '"
                                 + SCHEMA + "' AND table_type = 'BASE TABLE' ORDER BY table_name")]
    print("tables in datasource:", len(names))
    print("select tables:", call("POST", f"/api/agent/{AGENT_ID}/datasources/tables",
                                 {"datasourceId": ds["id"], "tables": names}, timeout=300))


def step_init():
    """提交初始化任务（后台执行），每 10 秒查询一次进度，直到结束；失败时报错退出。"""
    start = time.time()
    print("init schema (large: several minutes with a warm cache, 25-35 min without) ...", flush=True)
    resp = call("POST", f"/api/agent/{AGENT_ID}/datasources/init", timeout=120)
    job = data_of(resp)
    print("init:", resp.get("message"), "job", job and job.get("id"), flush=True)
    last = None
    while job and job.get("status") in ("PENDING", "RUNNING"):
        time.sleep(10)
        job = data_of(call("GET", f"/api/agent/{AGENT_ID}/datasources/init/status"))
        if not job:
            raise RuntimeError("init job disappeared")
        line = (f"  {job['status']} {job.get('phase') or ''} tables {job['tableDone']}/{job['tableTotal']}"
                f" docs {job['docDone']}/{job['docTotal']}")
        if line != last:
            print(line, f"({(time.time() - start) / 60:.1f} min)", flush=True)
            last = line
    if not job or job.get("status") != "SUCCEEDED":
        raise RuntimeError(f"init failed: {job and job.get('errorMsg')}")
    print("init: succeeded", f"{(time.time() - start) / 60:.1f} min")


def read_jsonl(name):
    with open(KNOWLEDGE_DIR / name, encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def step_business():
    ds = find_datasource()
    if ds is None:
        raise RuntimeError("datasource not found, run the 'datasource' step first")
    existing = {k["businessTerm"] for k in data_of(call("GET", f"/api/business-knowledge?agentId={AGENT_ID}"))}
    added = 0
    for b in read_jsonl("business.jsonl"):
        if b["businessTerm"] in existing:
            continue
        call("POST", "/api/business-knowledge", {
            "businessTerm": b["businessTerm"], "description": b["description"],
            "synonyms": ",".join(b.get("synonyms") or []), "isRecall": True, "agentId": AGENT_ID,
            "datasourceId": ds["id"]})
        added += 1
    print("business knowledge added:", added, "already present:", len(existing))


def multipart(fields, file_field=None, file_path=None):
    boundary = uuid.uuid4().hex
    parts = []
    for name, value in fields.items():
        parts.append(f"--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n"
                     f"Content-Type: text/plain; charset=utf-8\r\n\r\n{value}\r\n".encode("utf-8"))
    if file_path:
        filename = os.path.basename(file_path)
        ctype = mimetypes.guess_type(filename)[0] or "text/markdown"
        with open(file_path, "rb") as f:
            content = f.read()
        parts.append(f"--{boundary}\r\nContent-Disposition: form-data; name=\"{file_field}\"; filename=\"{filename}\"\r\n"
                     f"Content-Type: {ctype}\r\n\r\n".encode("utf-8") + content + b"\r\n")
    parts.append(f"--{boundary}--\r\n".encode("utf-8"))
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


def existing_titles():
    titles, page = set(), 1
    while True:
        resp = call("POST", "/api/agent-knowledge/query/page", {"agentId": AGENT_ID, "pageNum": page, "pageSize": 100})
        rows = resp.get("data") or []
        titles.update(r["title"] for r in rows)
        if len(rows) < 100:
            return titles
        page += 1


def step_knowledge():
    have = existing_titles()
    added = 0
    docs = read_jsonl("manifest.jsonl")
    for i, m in enumerate(docs, 1):
        if m["title"] not in have:
            body, ctype = multipart({"agentId": AGENT_ID, "title": m["title"], "type": "DOCUMENT",
                                     "splitterType": "parent-child"}, "file", KNOWLEDGE_DIR / m["file"])
            call("POST", "/api/agent-knowledge/create", raw=body, content_type=ctype, timeout=120)
            added += 1
        if i % 100 == 0:
            print(f"  documents {i}/{len(docs)}", flush=True)
    for q in read_jsonl("qa_faq.jsonl"):
        if q["title"] in have:
            continue
        body, ctype = multipart({"agentId": AGENT_ID, "title": q["title"], "type": q["type"],
                                 "question": q["question"], "content": q["answer"]})
        call("POST", "/api/agent-knowledge/create", raw=body, content_type=ctype, timeout=120)
        added += 1
    print("agent knowledge submitted:", added, "already present:", len(have),
          "(embedding runs asynchronously in the backend, use the 'wait' step)")


def knowledge_status():
    rows = mysql(f"SELECT 'agent_knowledge', embedding_status, COUNT(*) FROM agent_knowledge WHERE agent_id = {AGENT_ID} "
                 "AND is_deleted = 0 GROUP BY embedding_status UNION ALL "
                 f"SELECT 'business_knowledge', embedding_status, COUNT(*) FROM business_knowledge "
                 f"WHERE agent_id = {AGENT_ID} AND is_deleted = 0 GROUP BY embedding_status", DATA_AGENT_DB)
    return {(r[0], r[1]): int(r[2]) for r in rows}


def step_wait(timeout_min=60):
    start = time.time()
    while True:
        status = knowledge_status()
        busy = sum(n for (_, s), n in status.items() if s in ("PENDING", "PROCESSING"))
        print(f"  {(time.time() - start) / 60:.1f} min: {dict(sorted(status.items()))}", flush=True)
        if busy == 0:
            failed = sum(n for (_, s), n in status.items() if s == "FAILED")
            print("knowledge embedding finished" + (f", {failed} FAILED" if failed else ""))
            return
        if time.time() - start > timeout_min * 60:
            raise RuntimeError(f"still {busy} knowledge items pending after {timeout_min} min")
        time.sleep(15)


def es_count(query):
    return call("POST", f"/{ES_INDEX}/_count", {"query": query}, base=ES_URL)["count"]


def step_verify():
    ds = find_datasource()
    print("ES index", ES_INDEX, "total:", es_count({"match_all": {}}))
    for vt in ("table", "column", "businessTerm", "agentKnowledge"):
        print(f"  vectorType={vt}:", es_count({"term": {"metadata.vectorType.keyword": vt}}))
    if ds:
        print(f"  datasourceId={ds['id']} ({SCHEMA}):", es_count({"term": {"metadata.datasourceId.keyword": str(ds["id"])}}))
        tables = mysql("SELECT COUNT(*), (SELECT COUNT(*) FROM information_schema.columns c JOIN information_schema.tables t "
                       "ON t.table_schema = c.table_schema AND t.table_name = c.table_name WHERE c.table_schema = '"
                       + SCHEMA + "' AND t.table_type = 'BASE TABLE') FROM information_schema.tables WHERE table_schema = '"
                       + SCHEMA + "' AND table_type = 'BASE TABLE'")[0]
        print(f"  expected from MySQL: tables={tables[0]} columns={tables[1]}")
    print("MySQL knowledge status:", dict(sorted(knowledge_status().items())))


STEPS = {"embedding": step_embedding, "datasource": step_datasource, "bind": step_bind, "init": step_init,
         "business": step_business, "knowledge": step_knowledge, "wait": step_wait, "verify": step_verify}

if __name__ == "__main__":
    unknown = [s for s in sys.argv[1:] if s not in STEPS]
    if not sys.argv[1:] or unknown:
        print(__doc__)
        sys.exit(1 if unknown else 0)
    for name in sys.argv[1:]:
        print(f"== {name}", flush=True)
        STEPS[name]()
