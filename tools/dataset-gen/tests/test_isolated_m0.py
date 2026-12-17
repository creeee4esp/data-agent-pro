"""隔离 m0 离线隔离测试。所有连接都由 mock 接管，禁止执行真实生成步骤。"""
import io
import os
import runpy
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import MagicMock, patch

from gen.local_data import data_root, dataset_output, metadata
from gen import core_data, db, isolated_m0


class IsolatedM0Test(unittest.TestCase):
    def setUp(self):
        self.cfg = isolated_m0.load_config()
        self.cli = runpy.run_path(str(isolated_m0.CONFIG.parents[1] / "gen.py"))
        self.enterContext(patch.dict(os.environ, {
            "DATASET_DB_USERNAME": "dataset_init_p5m0",
            "DATASET_DB_PASSWORD": "fixture",
        }))
        self.connect = self.enterContext(patch("pymysql.connect"))
        self.conn = self.connect.return_value
        self.cursor = self.conn.cursor.return_value.__enter__.return_value
        self.identity = ("enterprise_dw_p5m0", 3306, "dataset_init_p5m0")
        self.cursor.fetchone.side_effect = [self.identity, None]

    def test_legacy_config_and_alias(self):
        from gen import p5
        self.assertIs(p5, isolated_m0)
        legacy = self.cli["load_config"](isolated_m0.CONFIG.with_name("p5_m0.yaml"))
        self.assertEqual(self.cfg, dict(legacy, out_dir="out/isolated_m0"))
        with self.assertRaises(ValueError):
            db.connect(legacy)
        self.connect.assert_not_called()

    def test_external_root(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"DATA_AGENT_DATA_ROOT": tmp}):
            root = Path(tmp).resolve()
            self.assertEqual(root / "dataset-gen/out/s2-large", metadata("s2-large"))
            self.assertEqual(root / "dataset-gen/out", dataset_output("out"))
            self.assertEqual(Path("custom"), dataset_output("custom"))
            self.assertFalse((root / "dataset-gen").exists())
            (root / ".git").touch()
            with self.assertRaises(ValueError):
                data_root()
        with patch.dict(os.environ, {"DATA_AGENT_DATA_ROOT": "./data"}), self.assertRaises(ValueError):
            data_root()

    def test_independent_config_matches_m0_rules(self):
        original = self.cli["load_config"](isolated_m0.CONFIG.with_name("m0.yaml"))
        self.assertEqual("enterprise_dw", original["database"])
        self.assertIs(True, original["recreate"])
        self.assertEqual("enterprise_dw_p5m0", self.cfg["database"])
        self.assertIs(False, self.cfg["recreate"])
        self.assertEqual({"host": "127.0.0.1", "port": 3306}, self.cfg["db"])
        self.assertEqual("out/isolated_m0", self.cfg["out_dir"])
        for cfg in (original, self.cfg):
            for key in ("database", "db", "recreate", "out_dir"):
                del cfg[key]
        self.assertEqual(original, self.cfg)

    def reject(self):
        with self.assertRaises(ValueError), isolated_m0.session(self.cfg):
            self.fail("错误配置进入了生成阶段")
        self.connect.assert_not_called()

    def test_missing_credentials_and_admin_rejected(self):
        for key in ("DATASET_DB_USERNAME", "DATASET_DB_PASSWORD"):
            with self.subTest(key=key), patch.dict(os.environ):
                del os.environ[key]
                self.reject()
        for user in ("root", "benchmark_ro_p5m0", " ", "dataset_init_p5m0_extra"):
            with patch.dict(os.environ, DATASET_DB_USERNAME=user):
                self.reject()
        with patch.dict(os.environ, DATASET_DB_PASSWORD="  "):
            self.reject()

    def test_only_exact_database_allowed(self):
        for name in ("enterprise_dw", "saa_data_agent", "enterprise_dw_l",
                     "enterprise_dw_p5m0_copy", "ENTERPRISE_DW_P5M0"):
            with self.subTest(database=name):
                self.cfg["database"] = name
                self.reject()

    def test_recreate_and_overrides_rejected(self):
        for override in ({"recreate": True}, {"recreate": "false"}, {"extends": "m0.yaml"},
                         {"out_dir": "out"}, {"seed": 1}, {"questions": ["other.jsonl"]}):
            with patch.dict(self.cfg, override):
                self.reject()
        for override in ({"host": "localhost"}, {"port": 3307}, {"user": "root"}):
            with patch.dict(self.cfg["db"], override):
                self.reject()

    def test_generic_entry_cannot_prepare_or_connect_isolated_m0(self):
        self.cfg["recreate"] = True
        with self.assertRaises(ValueError):
            self.cli["prepare_database"](self.cfg)
        with self.assertRaises(ValueError):
            db.connect(self.cfg)
        self.connect.assert_not_called()

    def test_no_cli_overrides(self):
        for args in (["--config", "config/m0.yaml"], ["--steps", "noise"], ["--database", "other"]):
            with patch.object(sys, "argv", ["gen.py", "--p5-m0", *args]), redirect_stderr(io.StringIO()), \
                    patch("os.chdir"), self.assertRaises(SystemExit) as error:
                self.cli["main"]()
            self.assertEqual(2, error.exception.code)
        self.connect.assert_not_called()

    def test_wrong_server_identity_closes_before_generation(self):
        for identity in (("enterprise_dw", 3306, isolated_m0.USERNAME), (isolated_m0.DATABASE, 3307, isolated_m0.USERNAME),
                         (isolated_m0.DATABASE, 3306, "root")):
            self.cursor.fetchone.side_effect = [identity]
            with self.assertRaisesRegex(ValueError, "实际数据库"), isolated_m0.session(self.cfg):
                self.fail("连接身份错误")
        self.assertEqual(3, self.conn.close.call_count)
        self.assertEqual(3, self.cursor.execute.call_count)

    def test_existing_objects_only_read_metadata(self):
        self.cursor.fetchone.side_effect = [self.identity, ("trade_order", "BASE TABLE")]
        with self.assertRaisesRegex(ValueError, "已有表"), isolated_m0.session(self.cfg):
            self.fail("非空库不得进入生成阶段")
        statements = [call.args[0] for call in self.cursor.execute.call_args_list]
        self.assertEqual(["SELECT", "SHOW"], [s.split()[0] for s in statements])
        self.conn.close.assert_called_once()

    def test_cli_seven_mock_steps_and_private_log(self):
        names = ["core", "core_ext", "layers", "noise", "snapshot", "degrade", "validate"]
        self.assertEqual(names, list(self.cli["STEPS"]))
        seen = []
        steps = {name: (lambda cfg, conn, n=name: seen.append(n) or 0) for name in names}
        with tempfile.TemporaryDirectory() as tmp, patch("os.chdir"), \
                patch.object(sys, "argv", ["gen.py", "--isolated-m0"]), patch.dict(self.cli["STEPS"], steps), \
                patch("gen.isolated_m0.load_config", return_value=self.cfg), patch("pathlib.Path.mkdir"), \
                patch("gen.isolated_m0.tempfile.mkdtemp", return_value=tmp) as mkdir, redirect_stdout(io.StringIO()):
            self.assertEqual(0, self.cli["main"]())
            mkdir.assert_called_once_with(prefix="run-", dir=data_root() / "dataset-gen/out/isolated_m0")
            log = (Path(tmp) / "generator.log").read_text(encoding="utf-8")
            self.assertNotIn("fixture", log)
            self.assertIn("[validate]", log)
        self.assertEqual(names, seen)
        self.connect.assert_called_once_with(host="127.0.0.1", port=3306, database=isolated_m0.DATABASE,
                                             user=isolated_m0.USERNAME, password="fixture", charset="utf8mb4",
                                             local_infile=False, autocommit=True)
        self.conn.close.assert_called_once()

    def test_real_ddl_text_never_sends_drop(self):
        # 只检查实际 SQL 文件的分句和放行结果，游标不连接数据库。
        self.conn.p5_tables = set()
        for path in ("ddl/core/core_m0.sql", "ddl/layers/trade_m0.sql"):
            db.run_sql_file(self.conn, isolated_m0.CONFIG.parents[1] / path)
        db.execute(self.conn, "DROP TABLE IF EXISTS `ods_user_info_di`")
        statements = [call.args[0] for call in self.cursor.execute.call_args_list]
        self.assertEqual(8, len(self.conn.p5_tables))
        self.assertEqual(["CREATE"] * 5 + ["CREATE", "INSERT"] * 3, [s.split()[0] for s in statements])

    def test_forbidden_sql_never_reaches_cursor(self):
        self.conn.p5_tables = {"t"}
        for sql in ("DROP DATABASE enterprise_dw_p5m0", "DROP TABLE t", "TRUNCATE t",
                    "CREATE DATABASE x", "USE saa_data_agent", "INSERT INTO t.other SELECT 1",
                    "ALTER TABLE `t` .other DROP COLUMN x", "CREATE TABLE IF NOT EXISTS t (i INT)",
                    "ALTER TABLE external DROP COLUMN x", "DELETE FROM t"):
            with self.subTest(sql=sql), self.assertRaises(ValueError):
                db.execute(self.conn, sql)
        self.cursor.execute.assert_not_called()

    def test_m0_column_and_fk_degradation_still_allowed(self):
        self.conn.p5_tables = set()
        for sql in ("CREATE TABLE `t` LIKE `src`", "ALTER TABLE `t` DROP COLUMN `x`",
                    "ALTER TABLE `t` DROP FOREIGN KEY `fk`"):
            db.execute(self.conn, sql)
        with self.assertRaises(ValueError):
            db.execute(self.conn, "LOAD DATA LOCAL INFILE 't.csv' INTO TABLE `t` CHARACTER SET utf8mb4")
        self.assertEqual(3, self.cursor.execute.call_count)

    def test_failed_create_never_authorizes_existing_table(self):
        self.conn.p5_tables = set()
        self.cursor.execute.side_effect = db.pymysql.err.OperationalError(1050, "already exists")
        with self.assertRaises(db.pymysql.err.OperationalError):
            db.execute(self.conn, "CREATE TABLE t (i INT)")
        self.assertEqual(set(), self.conn.p5_tables)


class P5CsvTest(unittest.TestCase):
    def setUp(self):
        self.path = Path(self.enterContext(tempfile.TemporaryDirectory())) / "sample.csv"
        self.conn = MagicMock(p5_tables={"t"})
        self.cur = self.conn.cursor.return_value.__enter__.return_value
        self.cur.executemany.side_effect = lambda sql, rows: len(rows)
        self.log = self.enterContext(redirect_stdout(io.StringIO()))

    def load(self, columns=("id", "name")):
        db.load_csv(self.conn, "t", self.path, list(columns))

    def test_writer_and_mysql_fields(self):
        # 使用原始写入器的格式，不调用 generate。期望值按 LOAD DATA 默认转义规则列出。
        columns = ["id", "name", "city", "empty", "price", "dt", "remark", "path", "escaped"]
        writer = core_data._CsvWriter(self.path, columns)
        try:
            writer.write([0, "普通中文", None, "", "12.30", "2025-01-01 01:02:03",
                          'a,"b"\n第二行', r"C:\\tmp\\file", r"a\tb\nc"])
        finally:
            writer.close()
        self.assertIn(b",\\N,,12.30,", self.path.read_bytes())
        self.load(columns)
        sql, rows = self.cur.executemany.call_args.args
        self.assertEqual([("0", "普通中文", None, "", "12.30", "2025-01-01 01:02:03",
                           'a,"b"\n第二行', r"C:\tmp\file", "a\tb\nc")], rows)
        self.assertEqual(len(columns), sql.count("%s"))
        self.cur.execute.assert_not_called()
        self.conn.commit.assert_called_once()

    def test_mysql_markers(self):
        self.path.write_bytes(b'id,name\n1,NULL\n2,"NULL"\n3,\\\\N\n4,\\N\n5,plain\n')
        self.load()
        self.assertEqual([("1", None), ("2", "NULL"), ("3", r"\N"), ("4", None), ("5", "plain")],
                         self.cur.executemany.call_args.args[1])

    def test_batch_boundaries(self):
        for count, sizes in ((1, [1]), (500, [500]), (1001, [500, 500, 1])):
            with self.subTest(count=count):
                self.cur.reset_mock()
                self.path.write_bytes(b"id,name\n" + b"0,x\n" * count)
                self.load()
                self.assertEqual(sizes, [len(c.args[1]) for c in self.cur.executemany.call_args_list])
                self.assertIn(f"total={count} imported={count} batches={len(sizes)}", self.log.getvalue())

    def test_invalid_file(self):
        for data in (b"", b"id,name\n", b"name,id\n1,a\n", b"id,name\n1\n",
                     b"id,name\n1,a,b\n", b'id,name\n1,"unterminated\n', b"id,name\n1,end\\\n"):
            with self.subTest(data=data):
                self.path.write_bytes(data)
                with self.assertRaises(ValueError):
                    self.load()
        self.cur.executemany.assert_not_called()

    def test_values_are_bound(self):
        payload = "x'); DELETE FROM t; --"
        self.path.write_bytes(f"id,name\n1,{payload}\n".encode())
        self.load()
        sql, rows = self.cur.executemany.call_args.args
        self.assertNotIn(payload, sql)
        self.assertEqual([("1", payload)], rows)

    def test_reject_unsafe_targets_and_identifiers(self):
        self.path.write_bytes(b"id,name\n1,a\n")
        for table, cols in (("foreign_table", ["id", "name"]), ("other.t", ["id", "name"]),
                            ("t", ["id", "bad" + chr(96)]), ("t", ["id", "id"])):
            with self.subTest(table=table, columns=cols), self.assertRaises(ValueError):
                db.load_csv(self.conn, table, self.path, cols)
        self.cur.executemany.assert_not_called()
        self.cur.execute.assert_not_called()

    def test_second_batch_failure_rolls_back_file(self):
        self.path.write_bytes(b"id,name\n" + b"0,x\n" * 1001)
        self.cur.executemany.side_effect = [500, db.pymysql.err.IntegrityError(1062, "sensitive")]
        with self.assertRaises(db.pymysql.err.IntegrityError):
            self.load()
        self.assertEqual(2, self.cur.executemany.call_count)
        self.conn.begin.assert_called_once()
        self.conn.rollback.assert_called_once()
        self.conn.commit.assert_not_called()
        self.assertIn("failed_batch=2", self.log.getvalue())
        self.assertIn("total=1001 imported=0", self.log.getvalue())
        self.assertNotIn("sensitive", self.log.getvalue())

    def test_partial_rowcount_is_failure(self):
        self.path.write_bytes(b"id,name\n1,x\n")
        self.cur.executemany.side_effect = [0]
        with self.assertRaises(ValueError):
            self.load()
        self.conn.rollback.assert_called_once()
        self.conn.commit.assert_not_called()

    def test_original_path_keeps_local_infile(self):
        conn = MagicMock(spec=["cursor"])
        db.load_csv(conn, "t", self.path, ["id", "name"])
        cur = conn.cursor.return_value.__enter__.return_value
        sql = cur.execute.call_args_list[1].args[0]
        self.assertIn("LOAD DATA LOCAL INFILE", sql)
        self.assertIn("OPTIONALLY ENCLOSED BY", sql)
        self.assertIn("IGNORE 1 LINES", sql)
        cur.executemany.assert_not_called()

    def test_offline_driver_combines_and_escapes_values(self):
        # 只使用驱动的转义和拼批，不建 socket。拦截最终 execute。
        driver = db.pymysql.connections.Connection(defer_connect=True, user="offline", charset="utf8mb4")
        driver.server_status = 0
        self.path.write_bytes(b"id,name\n1,O'Brien\n2,\\N\n")
        with driver.cursor() as cursor, patch.object(cursor, "execute", return_value=2) as send:
            self.conn.cursor.return_value.__enter__.return_value = cursor
            self.load()
            send.assert_called_once()
            sql = bytes(send.call_args.args[0]).decode()
            self.assertIn(r"('1', 'O\'Brien'),('2', NULL)", sql)

    def test_commit_uncertain(self):
        self.path.write_bytes(b"id,name\n1,a\n")
        self.conn.commit.side_effect = db.pymysql.err.OperationalError(2013, "disconnected")
        with self.assertRaises(db.pymysql.err.OperationalError):
            self.load()
        self.conn.rollback.assert_called_once()
        self.assertIn("stage=commit total=1 imported=unknown", self.log.getvalue())

    def test_rollback_failure_preserves_original_error(self):
        self.path.write_bytes(b"id,name\n1,a\n")
        self.cur.executemany.side_effect = db.pymysql.err.IntegrityError(1062, "duplicate")
        self.conn.rollback.side_effect = db.pymysql.err.InterfaceError(0, "disconnected")
        with self.assertRaises(db.pymysql.err.IntegrityError):
            self.load()
        self.assertIn("imported=unknown", self.log.getvalue())
        self.assertIn("rollback=InterfaceError", self.log.getvalue())
