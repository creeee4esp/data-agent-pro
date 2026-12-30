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

"""纯离线测试，覆盖原生开关和旧版报告两种输入。"""
from contextlib import redirect_stdout
from io import StringIO
import json
from pathlib import Path
import tempfile
import unittest

import rag_ablation as rag


def example():
    questions = {}
    for i, key in enumerate(("gain", "loss", "ok", "miss")):
        questions[key] = dict(id=key, question=f"问题{i}", evidence="口径" if i < 2 else "",
                              gold_sql=f"SELECT {i}", tags=["共享标签", "标签|二"])
    reports = []
    for arm, (keep, retrieve) in rag.ARMS.items():
        run = dict(questionEvidence=keep, evidenceRecall=retrieve, questions=4, joinGraph=False,
                   linker="agentic", chatModel="model", dataset="jdbc:example", tables=10)
        rows = []
        for key, q in questions.items():
            passed = key == "ok" or (key == "gain" and retrieve) or (key == "loss" and not retrieve)
            row = dict(id=key, ex=passed, exStrict=passed, exApprox=passed, sql="SQL 示例",
                       hasQuestionEvidence=bool(q["evidence"]), failStage=None if passed else "wrongSql")
            if retrieve:
                row["recalledEvidence"] = "检索内容" if key != "miss" else "无"
            rows.append(row)
        reports.append(dict(run=run, questions=rows))
    return questions, {k: "demo" for k in questions}, reports


class AblationTest(unittest.TestCase):
    def test_pair_by_id_not_position_or_aggregate(self):
        q, src, r = example()
        r[2]["questions"].reverse()
        summary, cases = rag.analyze(q, src, r)
        s = summary["metrics"]["ex"]
        self.assertEqual(s["correct"], dict(A=2, B=2, C=2, D=2))
        self.assertEqual(s["pairs"]["AC"], dict(gains=1, losses=1, bothRight=1, bothWrong=1, deltaPp=0,
                                                pExact=1, bootstrap95Pp=[-75, 75]))
        self.assertIsNone(s["pairs"]["AB"]["bootstrap95Pp"])
        self.assertEqual([c["transitions"]["AC"] for c in cases], ["gain", "loss", "bothWrong"])
        self.assertEqual(summary["slices"]["有提示"]["n"], 2)
        self.assertEqual(summary["slices"]["标签/共享标签"]["n"], 4)
        self.assertEqual(summary["retrieved"], dict(C=3, D=3))
        self.assertEqual(summary["failStages"]["C"], {"wrongSql": 2})
        self.assertEqual(summary["flipStages"]["AC"], {"gain": {"wrongSql": ["gain"]},
                                                      "loss": {"wrongSql": ["loss"]}})
        self.assertIn("emptyRetrieval", cases[-1]["arms"]["D"]["signals"])
        self.assertIn(r"标签\|二", rag.markdown(summary))
        self.assertNotIn("检索内容", rag.dump(cases))

    def test_exact_test_uses_discordant_pairs_only(self):
        ids = range(11)
        before = {i: dict(ex=i == 0) for i in ids}
        after = {i: dict(ex=0 < i < 8) for i in ids}
        result = rag.paired({"A": before, "C": after}, ids, "AC")
        self.assertAlmostEqual(result["pExact"], 2 * (1 + 8) / 256)
        self.assertAlmostEqual(result["deltaPp"], 600 / 11)
        self.assertEqual(rag.paired({"A": before, "C": before}, ids, "AC")["pExact"], 1)

    def test_exceptions_stay_in_denominator_and_are_separated(self):
        q, src, r = example()
        r[2]["questions"][2] = dict(id="ok", ex=False, failStage="recall", exception="连接超时")
        summary, cases = rag.analyze(q, src, r)
        self.assertEqual(summary["exceptions"], ["ok"])
        self.assertEqual(summary["slices"]["排除任一组异常"]["n"], 3)
        for stats in summary["metrics"].values():
            self.assertEqual((stats["n"], stats["correct"]["C"]), (4, 1))
        self.assertEqual(summary["drift"]["CD"], ["ok"])
        self.assertEqual(summary["drift"]["retrieval"], ["ok"])
        self.assertIn("retrievalUnavailable", cases[2]["arms"]["C"]["signals"])
        self.assertNotIn("连接超时", rag.dump(cases))

    def test_signals_separate_relaxed_approximate_and_execution(self):
        q, src, r = example()
        r[0]["questions"][1].update(exStrict=False)
        r[0]["questions"][0].update(exApprox=True, selectFullHit=False)
        r[0]["questions"][3].update(recallFullHit=False, execError="SQL 错误")
        q["gain"]["alt_sqls"] = ["SELECT COUNT(*) FROM T;"]
        r[2]["questions"][0].update(recalledEvidence="例如 select count(*)\nfrom t")
        summary, cases = rag.analyze(q, src, r, True)
        self.assertEqual(summary["referenceSqlInEvidence"], ["gain"])
        self.assertEqual(summary["slices"]["排除检索结果含参考 SQL"]["n"], 3)
        self.assertEqual(cases[0]["arms"]["A"]["signals"], ["selectionMiss", "approxOnly"])
        self.assertIn("relaxedOnly", cases[1]["arms"]["A"]["signals"])
        self.assertEqual(cases[-1]["arms"]["A"]["signals"], ["recallMiss", "executionError"])
        self.assertEqual(cases[-1]["arms"]["A"]["execError"], "SQL 错误")
        self.assertIn("检索内容", rag.dump(cases))

    def test_overlap_is_a_review_signal_not_an_execution_score(self):
        q = dict(gold_sql="SELECT 1;", alt_sqls=["SELECT * FROM order_view"])
        for generated in ("SELECT 10", "SELECT * FROM order_view_bak"):
            self.assertFalse(rag.reference_overlap(q, dict(recalledEvidence=generated)))
        self.assertTrue(rag.reference_overlap(q, dict(recalledEvidence="select *\nfrom order_view;")))

    def test_empty_retrieval_keeps_original_hint_when_enabled(self):
        q, src, r = example()
        q["ok"]["evidence"] = None
        for report, expected in zip(r, ["none", "question", "none", "question"]):
            row = report["questions"][0]
            row["evidenceSource"] = expected
            if report["run"]["evidenceRecall"]:
                row["recalledEvidence"] = "  无  "
        summary, cases = rag.analyze(q, src, r)
        self.assertEqual(summary["retrieved"], {"C": 2, "D": 2})
        self.assertFalse(cases[0]["arms"]["D"]["retrieved"])
        self.assertEqual(summary["slices"]["无提示"]["n"], 2)

    def test_malformed_or_confounded_inputs_rejected(self):
        for change in (
            lambda r: r["run"].update(questionEvidence=True),
            lambda r: r["run"].update(label="rag-1111111111111111-A"),
            lambda r: r["run"].update(evidenceRecall=True),
            lambda r: r["run"].update(chatModel="other"),
            lambda r: r["run"].update(dataset="other"),
            lambda r: r["run"].update(embeddingModel="other"),
            lambda r: r["run"].update(tables=12),
            lambda r: r["run"].update(joinGraph=True),
            lambda r: r["questions"].pop(),
            lambda r: r["questions"][0].update(id="miss"),
            lambda r: r["questions"][0].update(id="unknown"),
            lambda r: r["questions"][0].update(hasQuestionEvidence=False),
            lambda r: r["questions"][0].update(ex="false"),
            lambda r: r["questions"][0].update(exStrict=True),
            lambda r: r["questions"][0].pop("exApprox"),
            lambda r: r["questions"][0].update(recalledEvidence="意外的知识"),
            lambda r: r["questions"][0].update(evidenceSource="both"),
        ):
            q, src, r = example()
            change(r[0])
            with self.subTest(report=r[0]), self.assertRaises(ValueError):
                rag.analyze(q, src, r)

    def test_prepare_and_legacy_reports(self):
        q, src, r = example()
        with tempfile.TemporaryDirectory() as tmp, redirect_stdout(StringIO()):
            root = Path(tmp)
            original = root / "example.jsonl"
            original.write_text("\n".join(map(rag.dump, q.values())), encoding="utf-8")
            with self.assertRaises(ValueError):
                rag.read_questions([original, original])
            rag.main(["prepare", "--questions", str(original), "--out", str(root)])
            plan = json.loads((root / "plan.json").read_text(encoding="utf-8"))
            self.assertEqual([item["arm"] for item in plan], list("ABCD"))
            for item in plan:
                self.assertEqual(item["questions"], "original.jsonl" if item["arm"] in "BD" else "masked.jsonl")
                self.assertEqual(item["evidenceRecall"], item["arm"] in "CD")
            self.assertEqual(rag.read_questions([root / "original.jsonl"])[0], q)
            masked, _ = rag.read_questions([root / "masked.jsonl"])
            self.assertFalse(any(rag.has_hint(row) for row in masked.values()))
            with self.assertRaises(ValueError):
                rag.prepare(q, root)
            paths = []
            for arm, report in zip(rag.ARMS, r):
                report["run"].pop("questionEvidence")
                report["run"]["label"] = rag.labels(q)[arm]
                for row in report["questions"]:
                    row.pop("hasQuestionEvidence")
                paths.append(str(root / (arm + ".json")))
                Path(paths[-1]).write_text(rag.dump(report), encoding="utf-8")
            rag.main(["report", "--questions", str(original), "--reports", *paths, "--out", str(root)])
            self.assertTrue((root / "summary.md").is_file())
            self.assertEqual(len((root / "bad-cases.jsonl").read_text(encoding="utf-8").splitlines()), 3)
            summary = (root / "summary.json").read_text(encoding="utf-8")
            self.assertNotIn("jdbc:example", summary)
            self.assertEqual(json.loads(summary)["metrics"]["ex"]["n"], 4)
            r[0]["run"]["label"] = r[1]["run"]["label"]
            with self.assertRaisesRegex(ValueError, "prepare"):
                rag.analyze(q, src, r)
