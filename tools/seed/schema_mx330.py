"""本机 enterprise_dw_l 列向量和表元数据初始化。--check 只读预检并试算两张表。"""
import argparse
import json
import math
import os
import subprocess
import sys
import tempfile
import threading
import msvcrt
import time
import uuid
import xml.etree.ElementTree as ET
from contextlib import contextmanager
from pathlib import Path

import pymysql
import requests

from seed_dataagent import (AGENT_ID, BASE, DATA_AGENT_DB, EMBEDDING_MODEL, ES_INDEX,
                            ES_URL, MYSQL_PASSWORD, MYSQL_USER, REPO, SCHEMA)

TARGET = REPO / "data-agent-management/target"
API = f"{BASE}/api/agent/{AGENT_ID}/datasources"
INDEX = f"{ES_URL}/{ES_INDEX}"
PORT = 11435
GPU = f"http://127.0.0.1:{PORT}"
BATCH = 32
OPTIONS = dict(num_ctx=1024, num_batch=128, num_gpu=99)
http = requests.Session()
http.trust_env = False


def request(url, body=None, timeout=30, **kw):
    method = "POST" if body is not None or "data" in kw else "GET"
    r = http.request(method, url, json=body, timeout=timeout, allow_redirects=False, **kw)
    if not 200 <= r.status_code < 300:
        raise RuntimeError(f"{url}: HTTP {r.status_code} {r.text[:220]}")
    data = r.json()
    if data.get("success") is False or data.get("_shards", {}).get("failed"):
        raise RuntimeError(str(data.get("message", "ES 分片查询失败")))
    return data


def binding():
    ds = request(API + "/active")["data"]
    db = ds["datasource"]
    if db["databaseName"] != SCHEMA or db["host"] not in ("127.0.0.1", "localhost") or int(db["port"]) != 3306:
        raise RuntimeError("智能体当前数据源不是本机 " + SCHEMA)
    return ds["datasourceId"]


def clear_snapshot(ds):
    """删除这个数据源的结构快照（docs/specs/2026-12-30-schema-incremental-sync-spec.md 5.2）。表不存在时跳过。"""
    with pymysql.connect(host="127.0.0.1", user=MYSQL_USER, password=MYSQL_PASSWORD,
                         database=DATA_AGENT_DB, connect_timeout=5) as conn, conn.cursor() as cur:
        cur.execute("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=%s "
                    "AND table_name='schema_doc_snapshot'", (DATA_AGENT_DB,))
        if cur.fetchone()[0]:
            cur.execute("DELETE FROM schema_doc_snapshot WHERE datasource_id=%s", (ds,))
            conn.commit()


def inventory(ds):
    with pymysql.connect(host="127.0.0.1", user=MYSQL_USER, password=MYSQL_PASSWORD,
                         database=DATA_AGENT_DB, connect_timeout=5) as conn, conn.cursor() as cur:
        cur.execute("SELECT model_name FROM model_config WHERE model_type='EMBEDDING' "
                    "AND is_active=1 AND is_deleted=0")
        if cur.fetchall() != ((EMBEDDING_MODEL,),):
            raise RuntimeError("项目启用的嵌入模型与脚本不一致")
        cur.execute("SELECT t.table_name,c.column_name FROM information_schema.tables t "
                    "JOIN information_schema.columns c USING(table_schema,table_name) "
                    "WHERE t.table_schema=%s AND t.table_type='BASE TABLE' ORDER BY t.table_name,c.ordinal_position",
                    (SCHEMA,))
        cols = cur.fetchall()
        tables = sorted({t for t, _ in cols})
        if not tables:
            raise RuntimeError("未找到业务表")
        print(f"Agent {AGENT_ID} / 数据源 {ds} / {SCHEMA}：{len(tables)} 表，{len(cols)} 列")
        return tables, cols


def classpath():
    # 复用本机 Maven 构建记录中的依赖路径，不读取任何已有向量。
    classes = TARGET / "classes"
    if classes.is_dir():
        reports = (TARGET / "surefire-reports").glob("TEST-*.xml")
        for report in sorted(reports, key=lambda f: f.stat().st_mtime, reverse=True)[:5]:
            node = ET.parse(report).find(".//property[@name='java.class.path']")
            if node is not None:
                jars = [Path(x) for x in node.get("value").split(os.pathsep) if x.endswith(".jar")]
                if jars and all(j.is_file() and j.is_relative_to(Path.home()/".m2"/"repository") for j in jars):
                    return os.pathsep.join(map(str, [classes, *jars]))
    raise RuntimeError("缺少本地 Java 构建依赖。请先在项目根目录用 JDK 17 运行 mvnw.cmd -pl data-agent-management test -Dtest=InEnumValidatorTest -Djacoco.skip=true")


def documents(ds, tables, folder):
    jdk = Path(os.getenv("SCHEMA_JAVA_HOME", r"C:\web\Java\jdk-17.0.10"))
    argfile = folder / "classpath.txt"
    argfile.write_text('-cp "' + classpath().replace(chr(92), "/") + '"', encoding="utf-8")
    payload = dict(schema=SCHEMA, tables=tables, datasourceId=ds, user=MYSQL_USER, password=MYSQL_PASSWORD)
    cmd = [jdk/"bin/java.exe", "-Dfile.encoding=UTF-8", "@"+str(argfile), Path(__file__).with_name("SchemaDocuments.java")]
    done = threading.Event()

    def report():
        start = time.monotonic()
        while not done.wait(3):
            print(f"\r正在读取 MySQL 元数据，已等待 {time.monotonic()-start:.0f} 秒…", end="", flush=True)

    thread = threading.Thread(target=report, daemon=True)
    thread.start()
    try:
        result = subprocess.run(cmd, input=json.dumps(payload).encode(), stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, timeout=900)
    finally:
        done.set()
        thread.join()
        print()
    if result.returncode:
        print(result.stderr.decode("utf8", "replace")[-800:].replace(MYSQL_PASSWORD, "***"))
        raise RuntimeError("项目 Schema 提取失败")
    return [json.loads(line[11:]) for line in result.stdout.splitlines() if line.startswith(b"SCHEMA_DOC ")]


@contextmanager
def gpu_server(folder):
    exe = Path(os.environ["LOCALAPPDATA"]) / "Programs/Ollama/ollama.exe"
    env = dict(os.environ, OLLAMA_HOST=f"127.0.0.1:{PORT}", OLLAMA_IGPU_ENABLE="0",
               OLLAMA_VULKAN="false", CUDA_VISIBLE_DEVICES="0",
               OLLAMA_KEEP_ALIVE="60m", OLLAMA_NUM_PARALLEL="1", OLLAMA_MAX_LOADED_MODELS="1")
    log = folder / "ollama.log"
    with log.open("wb") as out:
        proc = subprocess.Popen([exe, "serve"], env=env, stdout=out, stderr=out,
                                creationflags=subprocess.CREATE_NO_WINDOW)
        try:
            for _ in range(60):
                if proc.poll() is not None:
                    raise RuntimeError("专用 Ollama 启动失败，检查 11435 是否被占用")
                lines = log.read_text(errors="replace", encoding="utf8").splitlines()
                devices = [x for x in lines if "inference compute" in x]
                if devices:
                    break
                time.sleep(1)
            if len(devices) != 1 or not all(x in devices[0] for x in ("library=CUDA", "NVIDIA", "MX330")):
                raise RuntimeError("未确认 NVIDIA MX330 CUDA 设备，停止以避免 CPU 回退")
            embed(["schema gpu check"])
            verify_gpu()
            print(f"已确认 NVIDIA MX330 / CUDA（全部模型层已加载到显存），{EMBEDDING_MODEL}，1024 维")
            yield
        finally:
            if proc.poll() is None:
                try:
                    request(GPU+"/api/embed", dict(model=EMBEDDING_MODEL, input="", keep_alive=0, options=OPTIONS), timeout=4)
                except Exception:
                    pass
                if proc.poll() is None:
                    proc.terminate()
                proc.wait(timeout=10)


def verify_gpu():
    models = request(GPU+"/api/ps")["models"]
    if not any(m["name"] == EMBEDDING_MODEL and m["size_vram"] == m["size"] > 0 for m in models):
        raise RuntimeError("模型没有完整加载到 MX330 显存，已停止")


def embed(texts):
    result = request(GPU+"/api/embed", dict(model=EMBEDDING_MODEL, input=texts, truncate=False, options=OPTIONS), timeout=150)
    vectors = result["embeddings"]
    if len(vectors) != len(texts) or any(len(v)!=1024 or not math.isfinite(math.hypot(*v)) or not any(v) for v in vectors):
        raise RuntimeError("模型返回向量无效")
    return vectors


def identity(meta):
    return (meta["vectorType"], meta.get("tableName", ""), meta["name"])


def es_ids(ds, require_vector=False):
    # 只读取元数据和 ID，重跑时覆盖同一条记录，不获取旧的向量。
    filters = [{"term": {"metadata.datasourceId.keyword": str(ds)}},
               {"terms": {"metadata.vectorType.keyword": ["table", "column"]}}]
    if require_vector:
        filters.append({"exists": {"field": "embedding"}})
    page = request(INDEX+"/_search?scroll=2m", {
        "query": {"bool": {"filter": filters}}, "sort": ["_doc"], "size": 2000,
        "_source": ["metadata.name", "metadata.tableName", "metadata.vectorType"]})
    found = {}
    sid = page["_scroll_id"]
    try:
        while page["hits"]["hits"]:
            for item in page["hits"]["hits"]:
                key = identity(item["_source"]["metadata"])
                if key in found:
                    raise RuntimeError(f"已有重复 Schema 文档 {key}，请先检查索引")
                found[key] = item["_id"]
            page = request(ES_URL+"/_search/scroll", {"scroll_id": sid, "scroll": "2m"})
            sid = page["_scroll_id"]
    finally:
        http.delete(ES_URL+"/_search/scroll", json={"scroll_id": [sid]}, timeout=10)
    return found


def write_batch(docs, vectors=None):
    # Spring AI Document 反序列化需要非 null 的文本，表使用空文本占位。
    kind = "table" if vectors is None else "column"
    if any(d["metadata"]["vectorType"] != kind for d in docs):
        raise ValueError("批次类型与向量不一致")
    if vectors is not None and len(vectors) != len(docs):
        raise ValueError("向量数与列数不一致")
    lines = []
    for i, doc in enumerate(docs):
        lines.append(json.dumps({"index": {"_id": doc["id"]}}))
        payload = (dict(doc, embedding=vectors[i]) if vectors is not None
                   else {"id": doc["id"], "metadata": doc["metadata"], "content": ""})
        lines.append(json.dumps(payload, ensure_ascii=False, separators=(",", ":")))
    result = request(INDEX+"/_bulk", data=("\n".join(lines)+"\n").encode(),
                     headers={"Content-Type": "application/x-ndjson"}, timeout=90)
    if result.get("errors") or len(result["items"]) != len(docs):
        failed = next((x["index"] for x in result["items"] if x["index"].get("error")), {})
        raise RuntimeError("ES 写入失败 " + str(failed.get("error", ""))[:300])


def compute(batch):
    if any(d["metadata"]["vectorType"] != "column" for d in batch):
        raise ValueError("只有列文档可以调用嵌入模型")
    for attempt in range(3):
        try:
            vectors = embed([d["content"] for d in batch])
            verify_gpu()
            return vectors
        except (requests.RequestException, RuntimeError) as ex:
            if attempt == 2:
                raise
            print(f"\n本批推理异常，重试 {attempt+1}/2：{ex}")
            time.sleep(3)


def run(check, folder):
    if not (BASE == "http://127.0.0.1:8065" and ES_URL == "http://127.0.0.1:9201"
            and SCHEMA == "enterprise_dw_l" and EMBEDDING_MODEL == "qwen3-embedding:0.6b"
            and ES_INDEX == "spring-ai-document-index"):
        raise RuntimeError("本脚本仅用于本机 enterprise_dw_l 和项目默认 ES 索引，请检查环境变量")
    print("MX330 Schema 嵌入 | " + ("只读试算" if check else "全量重算列向量，表仅存元数据，不复用缓存"))
    ds = binding()
    tables, cols = inventory(ds)
    mapping = request(INDEX+"/_mapping")[ES_INDEX]["mappings"]["properties"]
    if mapping["embedding"].get("dims") != 1024:
        raise RuntimeError("ES 索引维度与模型不一致")
    if check:
        tables = tables[:2]
        cols = [(t, c) for t, c in cols if t in tables]
    print("提取表、字段、样本和关联关系，计算表家族…")
    docs = documents(ds, tables, folder)
    expected = {("table", "", t) for t in tables} | {("column", t, c) for t,c in cols}
    if len(docs) != len(expected) or {identity(d["metadata"]) for d in docs} != expected:
        raise RuntimeError("项目提取的 Schema 与 MySQL 不一致，未写入 ES")
    if any(d["metadata"].get("datasourceId") != str(ds) for d in docs):
        raise RuntimeError("Schema 数据源 ID 不匹配")
    old = es_ids(ds)
    if not check and old.keys() - expected:
        raise RuntimeError("ES 中存在不属于当前结构的旧表或列，请先核对数据源")
    for doc in docs:
        key = identity(doc["metadata"])
        doc["id"] = old.get(key) or str(uuid.uuid5(uuid.NAMESPACE_URL, json.dumps([ds, *key])))
    columns = [d for d in docs if d["metadata"]["vectorType"] == "column"]
    metadata = [d for d in docs if d["metadata"]["vectorType"] == "table"]
    total = len(columns)
    print(f"[1/2] 计算 {total} 个列向量，目标 {ES_INDEX}，启动独立 Ollama 端口 {PORT} …")
    with gpu_server(folder):
        if check:
            print(f"试算通过：{len(compute(columns))} 列，{len(metadata)} 张表不参与嵌入，无写入。")
            return
        if binding() != ds:
            raise RuntimeError("运行时智能体绑定已改变")
        start = time.monotonic()
        for pos in range(0, total, BATCH):
            batch = columns[pos:pos+BATCH]
            write_batch(batch, compute(batch))
            n = pos + len(batch)
            rate = n / (time.monotonic()-start)
            bar = "#" * int(16*n/total)
            print(f"\r列 [{bar:<16}] {n/total:6.2%} {n}/{total}  {rate:.1f} 条/s  剩余 {(total-n)/rate/60:.1f} 分钟  ",
                  end="", flush=True)
    print("\n[2/2] 写入表元数据（不调用模型）")
    for pos in range(0, len(metadata), 500):
        batch = metadata[pos:pos+500]
        write_batch(batch)
        print(f"\r表元数据 {pos+len(batch)}/{len(metadata)}", end="", flush=True)
    print("\n刷新 ES 并核对列向量和表元数据…")
    request(INDEX+"/_refresh")
    if es_ids(ds) != {identity(d["metadata"]): d["id"] for d in docs}:
        raise RuntimeError("ES 表或列不完整，请检查数据源")
    if es_ids(ds, True) != {identity(d["metadata"]): d["id"] for d in columns}:
        raise RuntimeError("ES 存在缺失的列向量或多余的表向量")
    if binding() != ds:
        raise RuntimeError("绑定已改变，已跳过选表")
    # ES 已被脚本直接改写：清掉结构快照，保存选表后自动触发的增量同步会按 ES 现有文档重建快照（不重算向量）
    clear_snapshot(ds)
    request(API+"/tables", dict(datasourceId=ds, tables=tables), timeout=180)
    if set(request(API+"/active")["data"]["selectTables"]) != set(tables):
        raise RuntimeError("ES 校验成功，但智能体选表校验未通过")
    print(f"完成！Agent {AGENT_ID} 已选中 {len(tables)} 张表，ES 已核对 {total} 个列向量，表向量为 0。")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    TARGET.mkdir(exist_ok=True)
    with (TARGET/"schema-mx330.lock").open("a+b") as lock:
        try:
            msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
        except OSError:
            raise RuntimeError("已有 Schema 嵌入任务运行中") from None
        with tempfile.TemporaryDirectory(dir=TARGET) as tmp:
            run(args.check, Path(tmp))


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        print("\n任务已取消，已提交的批次会保留。再次启动会全部重算。")
        sys.exit(130)
    except Exception as err:
        print(f"\n任务未完成：{err}")
        sys.exit(1)
