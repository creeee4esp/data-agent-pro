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

"""校验题集：在库里执行每道题的 gold_sql 和 alt_sqls。

检查项：能执行；结果非空（不是 0 行、也不是单个 NULL / 0）；每个 alt 与 gold 结果一致（数值保留两位小数，
order_matters=false 时不比较行顺序）；gold 只用到 tables 里列出的表。
另外把问题与知识库 QA / FAQ 的问题做字符相似度比较，列出过于相似的题（防止知识库直接给出答案）。

运行：python questions/validate_questions.py s3.jsonl [--db enterprise_dw_s]
"""
import argparse
import difflib
import json
import re
import subprocess
import sys
from decimal import Decimal, InvalidOperation
from pathlib import Path

HERE = Path(__file__).resolve().parent
MYSQL = r"C:\Users\elaipen\tools\mysql-8.0\bin\mysql.exe"
# 字符相似度阈值：0.6～0.75 多是句式相同（如"2025年各…是多少？"），需人工看；0.75 以上视为疑似重复
SIMILARITY_WARN = 0.75


def run(db, sql, attempts=3):
    # mysql 命令行偶尔会无报错地返回空输出：结果为空时重试，几次都为空才认为确实为空
    for _ in range(attempts):
        p = subprocess.run([MYSQL, "-uroot", "-proot", "--default-character-set=utf8mb4", "-N", "-B", db, "-e", sql],
                           capture_output=True, text=True, encoding="utf-8")
        err = "\n".join(line for line in p.stderr.splitlines() if "password" not in line)
        if p.returncode != 0 or err:
            return None, err
        rows = [line.split("\t") for line in p.stdout.splitlines()]
        if rows:
            return rows, None
    return [], None


def norm(rows, ordered):
    def cell(v):
        try:
            return str(Decimal(v).quantize(Decimal("0.01")))
        except (InvalidOperation, ValueError):
            return v
    out = [tuple(cell(v) for v in r) for r in rows]
    return out if ordered else sorted(out)


def trivial(rows):
    return not rows or (len(rows) == 1 and len(rows[0]) == 1 and rows[0][0] in ("NULL", "0", "0.00"))


def referenced_tables(sql):
    return {m.lower() for m in re.findall(r"\b(?:FROM|JOIN)\s+([A-Za-z_][A-Za-z0-9_]*)", sql, re.I)}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("file")
    ap.add_argument("--db", default="enterprise_dw_s")
    args = ap.parse_args()
    questions = [json.loads(l) for l in (HERE / args.file).read_text(encoding="utf-8").splitlines() if l.strip()]
    faq = [json.loads(l)["question"] for l in
           (HERE.parent / "knowledge" / "qa_faq.jsonl").read_text(encoding="utf-8").splitlines() if l.strip()]
    problems = 0
    for qd in questions:
        rows, err = run(args.db, qd["gold_sql"])
        issues = []
        if err:
            issues.append("gold error: " + err[:200])
        elif trivial(rows):
            issues.append(f"gold result trivial: {rows}")
        else:
            extra = referenced_tables(qd["gold_sql"]) - {t.lower() for t in qd["tables"]}
            if extra:
                issues.append(f"gold uses tables not in 'tables': {sorted(extra)}")
            gold = norm(rows, qd["order_matters"])
            for alt in qd["alt_sqls"]:
                arows, aerr = run(args.db, alt)
                if aerr:
                    issues.append("alt error: " + aerr[:200])
                elif norm(arows, qd["order_matters"]) != gold:
                    issues.append(f"alt differs: {norm(arows, qd['order_matters'])[:3]} vs gold {gold[:3]}")
        best = max(faq, key=lambda f: difflib.SequenceMatcher(None, qd["question"], f).ratio())
        ratio = difflib.SequenceMatcher(None, qd["question"], best).ratio()
        if ratio >= SIMILARITY_WARN:
            issues.append(f"similar to knowledge FAQ ({ratio:.2f}): {best}")
        status = "OK " if not issues else "BAD"
        problems += bool(issues)
        preview = "" if err or rows is None else str(rows[:2])[:80]
        print(f"{status} {qd['id']} rows={0 if rows is None else len(rows)} {preview}")
        for i in issues:
            print("    - " + i)
    print(f"{len(questions)} questions, {problems} with issues")
    sys.exit(1 if problems else 0)


if __name__ == "__main__":
    main()
