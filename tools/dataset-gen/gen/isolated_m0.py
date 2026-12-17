"""隔离 m0 仅初始化指定空库。普通生成器的重建路径不能复用。"""
import csv
import os
import re
import tempfile
import time
from contextlib import closing, contextmanager, redirect_stdout
from itertools import islice
from pathlib import Path

import pymysql
import yaml

from .local_data import dataset_output

DATABASE = "enterprise_dw_p5m0"
USERNAME = "dataset_init_p5m0"
CONFIG = Path(__file__).resolve().parents[1] / "config/isolated_m0.yaml"


def load_config():
    # 不调用支持 extends 的通用加载器，避免继承旧库及管理账号。
    return yaml.safe_load(CONFIG.read_text(encoding="utf-8"))


@contextmanager
def session(cfg):
    if (cfg["database"] != DATABASE or cfg["db"] != {"host": "127.0.0.1", "port": 3306}
            or cfg["recreate"] is not False or cfg["out_dir"] not in ("out/isolated_m0", "out/p5_m0")
            or "extends" in cfg or cfg["seed"] != 42 or cfg.get("core_ext")
            or cfg["layers"].get("rules") or cfg["noise"].get("version")
            or cfg["layers"]["sql_files"] != ["ddl/layers/trade_m0.sql"]
            or cfg["questions"] != ["questions/m0.jsonl"]):
        raise ValueError("隔离 m0 目标或 m0 配置不匹配")
    user = os.environ.get("DATASET_DB_USERNAME")
    password = os.environ.get("DATASET_DB_PASSWORD")
    if user != USERNAME or not password or not password.strip():
        raise ValueError("需要专用 DATASET_DB_USERNAME 和非空 DATASET_DB_PASSWORD")

    out = dataset_output("out/isolated_m0")
    conn = pymysql.connect(**cfg["db"], database=DATABASE, user=user, password=password,
                           charset="utf8mb4", local_infile=False, autocommit=True)
    with closing(conn):
        with conn.cursor() as cur:
            cur.execute("SELECT DATABASE(), @@port, SUBSTRING_INDEX(CURRENT_USER(), '@', 1)")
            if cur.fetchone() != (DATABASE, 3306, USERNAME):
                raise ValueError("隔离 m0 实际数据库、端口或认证账号不匹配")
            cur.execute("SHOW FULL TABLES")
            if cur.fetchone() is not None:
                raise ValueError("隔离 m0 库已有表或视图，拒绝覆盖")
        conn.p5_tables = set()
        out.mkdir(parents=True, exist_ok=True)
        cfg["out_dir"] = tempfile.mkdtemp(prefix="run-", dir=out)
        log = Path(cfg["out_dir"]) / "generator.log"
        print(f"隔离 m0 日志: {log}")
        with log.open("x", encoding="utf-8") as stream, redirect_stdout(stream):
            yield conn


# 只适配仓库 m0 的固定 SQL 模板。不得把初始化账号授权给其他库。
def check_sql(sql, tables):
    """返回是否发送和成功后才可登记的表名。"""
    text = sql.strip()
    if re.fullmatch(r"DROP TABLE IF EXISTS `?[a-zA-Z0-9_]+`?", text):
        # 原始分层和噪声代码在 CREATE 前先清表。隔离 m0 必须让同名 CREATE 直接失败。
        return False, None
    if text.startswith(("SELECT ", "SHOW CREATE TABLE ", "SET SESSION ")):
        return True, None
    match = re.match(r"(CREATE TABLE|INSERT INTO|ALTER TABLE) "
                     r"(?:`([a-zA-Z0-9_]+)`|([a-zA-Z0-9_]+))\s+(?!\s*\.)", text)
    if not match or text.startswith("CREATE TABLE IF "):
        raise ValueError("隔离 m0 禁止非 m0 SQL 或跨库写入")
    table = match[2] or match[3]
    if match[1] == "CREATE TABLE":
        return True, table
    if table not in tables:
        raise ValueError("隔离 m0 只允许写入本次创建的表")
    return True, None


# _CsvWriter 使用双写引号。LOAD DATA 还会处理默认反斜杠转义，不能用
# csv.reader(escapechar="\\")，否则 \N 和 \t 在类型判断前就会丢失。
_ESCAPES = {"0": "\0", "b": "\b", "n": "\n", "r": "\r", "t": "\t", "Z": "\x1a"}


def _field(value):
    if value == r"\N":
        return None
    if "\\" not in value:
        return value

    def unescape(match):
        char = match[1]
        if char in ('', '"'):
            raise ValueError("反斜杠与 CSV 字段边界有歧义")
        return _ESCAPES.get(char, char)

    return re.sub(r"\\(.|$)", unescape, value, flags=re.DOTALL)


def _rows(stream, columns):
    # csv.reader 会丢弃外层引号。仅出现 NULL 字样时需要原记录区分 NULL 和 "NULL"。
    raw = []

    def lines():
        for line in stream:
            raw.append(line)
            yield line

    reader = csv.reader(lines(), strict=True)
    try:
        if next(reader, None) != list(columns):
            raise ValueError("CSV 为空或表头与导入列不匹配")
        raw.clear()
        for row in reader:
            if len(row) != len(columns):
                raise ValueError(f"CSV 第 {reader.line_num} 行列数不匹配")
            if "NULL" in row:
                fields = re.findall(r'("(?:[^"]|"")*"|[^",\n]*)(?:,|\n)', "".join(raw) + "\n")
                yield tuple(None if fields[i] == "NULL" else _field(v) for i, v in enumerate(row))
            else:
                yield tuple(map(_field, row))
            raw.clear()
    except csv.Error as exc:
        raise ValueError(f"CSV 第 {reader.line_num} 行格式错误") from exc


def insert_csv(conn, table, csv_path, columns):
    """一份核心表 CSV 一个事务。只绑定数据值，标识符来自核心表定义。"""
    if (not columns or len(set(columns)) != len(columns)
            or not all(re.fullmatch(r"[A-Za-z0-9_]+", name) for name in (table, *columns))):
        raise ValueError("隔离 m0 表名或列名不合法")
    names = ", ".join(f"`{c}`" for c in columns)
    params = ", ".join(["%s"] * len(columns))
    sql = f"INSERT INTO `{table}` ({names}) VALUES ({params})"
    # 仅检查一次不可变的 SQL 模板，所有批次共用同一表和同一连接。
    send, _ = check_sql(sql, conn.p5_tables)
    if not send:
        raise ValueError("隔离 m0 拒绝批量导入")

    started = time.perf_counter()
    total = "unknown"
    imported = batches = 0
    stage = "validate"
    try:
        with open(csv_path, encoding="utf-8", newline="") as stream:
            # 先完整检查文件，以便在第一批发送前拒绝坏行，失败时也有总数。
            total = sum(1 for _ in _rows(stream, columns))
            if not total:
                raise ValueError("CSV 缺少数据行")
            stream.seek(0)
            rows = _rows(stream, columns)
            stage = "begin"
            conn.begin()
            stage = "insert"
            with conn.cursor() as cur:
                while batch := list(islice(rows, 500)):
                    batches += 1
                    affected = cur.executemany(sql, batch)
                    if affected != len(batch):
                        raise ValueError(f"批量写入行数不符，预期 {len(batch)}，实际 {affected}")
                    imported += affected
            if imported != total:
                raise ValueError("CSV 验证后行数发生变化")
        stage = "commit"
        conn.commit()
    except BaseException as exc:
        rollback = "not_started"
        if stage in ("insert", "commit"):
            try:
                conn.rollback()
                rollback = "ok"
            except (pymysql.MySQLError, OSError) as error:
                # 连接断开可能同时导致回滚失败，不能覆盖第一处错误或声称已回滚。
                rollback = type(error).__name__
        uncertain = stage == "commit" or rollback not in ("ok", "not_started")
        # 不输出异常正文，避免将 SQL 参数或连接信息写入日志。
        code = exc.args[0] if isinstance(exc, pymysql.MySQLError) and exc.args else None
        print(f"{table} stage={stage} total={total} imported={'unknown' if uncertain else 0} "
              f"batches={batches} failed_batch={batches if stage == 'insert' else '-'} "
              f"rollback={rollback} error={type(exc).__name__} code={code if isinstance(code, int) else '-'} "
              f"elapsed_s={time.perf_counter() - started:.3f}", flush=True)
        raise
    print(f"{table} total={total} imported={imported} batches={batches} "
          f"elapsed_s={time.perf_counter() - started:.3f}", flush=True)
