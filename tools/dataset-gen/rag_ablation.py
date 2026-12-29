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

"""四组 EndToEndBenchmarkIT 报告的配对分析。用法见 RAG_ABLATION.md。"""
import argparse
from collections import Counter, defaultdict
import hashlib
import json
import math
from pathlib import Path
import random
import re


# (题集提示, 知识检索)。先固定提示开关，比较同一道题开关检索的结果。
ARMS = {"A": (False, False), "B": (True, False), "C": (False, True), "D": (True, True)}
PAIRS = ("AC", "BD", "AB", "CD")
SOURCES = {(False, False): "none", (True, False): "question", (False, True): "retrieved", (True, True): "both"}
TRANSITIONS = {(False, False): "bothWrong", (False, True): "gain", (True, False): "loss", (True, True): "bothRight"}
METRICS = ("ex", "exStrict", "exApprox")
CONTROLS = ("dataset", "tables", "chatModel", "linker", "joinGraph")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def dump(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, allow_nan=False)


def read_questions(paths):
    questions, sources = {}, {}
    for path in paths:
        for line_no, line in enumerate(path.read_text(encoding="utf-8-sig").splitlines(), 1):
            if not line.strip():
                continue
            q = json.loads(line)
            where = f"{path.name}#{line_no}"
            require(isinstance(q, dict), f"{where} 需要对象")
            for key in ("id", "question", "gold_sql"):
                require(isinstance(q.get(key), str) and q[key].strip(), f"{where} 无效的 {key}")
            require(q["id"] not in questions, f"{where} 重复题号 {q['id']}")
            require(q.get("evidence") is None or isinstance(q["evidence"], str), f"{where} evidence 需要字符串")
            for key in ("tags", "alt_sqls"):
                values = q.get(key, [])
                require(isinstance(values, list) and all(isinstance(v, str) for v in values),
                        f"{where} {key} 需要字符串列表")
            questions[q["id"]] = q
            sources[q["id"]] = path.stem
    require(questions, "题集为空")
    return questions, sources


def question_digest(questions):
    return hashlib.sha256(dump(questions).encode("utf-8")).hexdigest()[:16]


def labels(questions):
    digest = question_digest(questions)
    return {arm: f"rag-{digest}-{arm}" for arm in ARMS}


def prepare(questions, out):
    """兼容没有 questionEvidence 开关的版本。输出两个副本，绝不改动原题。"""
    out.mkdir(parents=True, exist_ok=True)
    paths = {False: out / "masked.jsonl", True: out / "original.jsonl"}
    plan_file = out / "plan.json"
    require(not any(p.exists() for p in (*paths.values(), plan_file)), "实验输入已存在，请换一个输出目录")
    for keep, path in paths.items():
        with path.open("x", encoding="utf-8") as f:
            for q in questions.values():
                print(dump(q if keep else dict(q, evidence="")), file=f)
    plan = []
    for arm, label in labels(questions).items():
        keep, retrieve = ARMS[arm]
        plan.append(dict(arm=arm, label=label, questions=paths[keep].name,
                         questionEvidence=keep, evidenceRecall=retrieve))
        print(arm, label, paths[keep], f"benchmark.evidence-recall={str(retrieve).lower()}")
    plan_file.write_text(json.dumps(plan, indent=2) + "\n", encoding="utf-8")


def has_hint(q):
    return bool((q.get("evidence") or "").strip())


def has_retrieval(row):
    return row.get("recalledEvidence", "").strip() not in ("", "无")


def index_rows(arm, report, questions, label):
    """校验原生开关，旧版报告必须提供 prepare 生成的标签。"""
    require(isinstance(report, dict), f"{arm} 报告格式错误")
    run, rows = report.get("run"), report.get("questions")
    require(isinstance(run, dict) and isinstance(rows, list), f"{arm} 缺少 run 或 questions")
    require(type(run.get("questions")) is int and len(rows) == run["questions"] == len(questions), f"{arm} 题数不符")
    for key in CONTROLS:
        require(key in run and run[key] not in (None, ""), f"{arm} 缺少 {key}")
    require(isinstance(run["joinGraph"], bool) and type(run["tables"]) is int and run["tables"] > 0,
            f"{arm} joinGraph 或 tables 无效")
    require(all(isinstance(run[k], str) and run[k].strip() for k in ("dataset", "chatModel", "linker")),
            f"{arm} 数据集或模型配置无效")
    keep, retrieve = ARMS[arm]
    require(run.get("evidenceRecall") is retrieve, f"{arm} evidenceRecall 开关不符")
    if "questionEvidence" in run:
        require(run["questionEvidence"] is keep, f"{arm} questionEvidence 开关不符")
        if re.fullmatch(r"rag-[0-9a-f]{16}-[ABCD]", str(run.get("label", ""))):
            require(run["label"] == label, f"{arm} 题集摘要或分组不符")
    else:
        require(run.get("label") == label, f"{arm} 缺少 questionEvidence，请用 prepare 生成的标签和题集")
    indexed = {}
    for row in rows:
        require(isinstance(row, dict) and isinstance(row.get("id"), str), f"{arm} 缺少 id")
        key = row["id"]
        where = f"{arm}/{key}"
        require(key in questions and key not in indexed, f"{where} 未知或重复题号")
        q = questions[key]
        if "tags" in row:
            require(row["tags"] == q.get("tags", []), f"{where} 标签不一致")
        if "hasQuestionEvidence" in row:
            require(row["hasQuestionEvidence"] is has_hint(q), f"{where} 原题提示不符")
        require(isinstance(row.get("recalledEvidence", ""), str), f"{where} 非法检索文本")
        found = has_retrieval(row)
        require(retrieve or not found, f"{where} 未开检索却返回了证据")
        expected = SOURCES[keep and has_hint(q), found]
        if "evidenceSource" in row:
            require(row["evidenceSource"] == expected, f"{where} evidenceSource 不符")
        require(isinstance(row.get("ex"), bool), f"{where} ex 需要布尔值")
        require(row.get("failStage") is None or isinstance(row["failStage"], str), f"{where} 失败阶段无效")
        require(not (row["ex"] and (row.get("failStage") or row.get("execError"))), f"{where} 通过状态矛盾")
        if row.get("exception"):
            # 基准在召回等阶段抛异常时只有 ex=false。保留在三个指标的分母内。
            require(not row["ex"], f"{where} 异常样本不能算通过")
            row = {"exStrict": False, "exApprox": False, **row}
        require(all(isinstance(row.get(m), bool) for m in METRICS), f"{where} 缺失或非法匹配指标")
        require(row["exStrict"] <= row["ex"] <= row["exApprox"], f"{where} 匹配指标矛盾")
        if retrieve and not row.get("exception"):
            require("recalledEvidence" in row, f"{where} 缺少检索结果")
        indexed[key] = row
    return indexed


def paired(rows, ids, pair, metric="ex"):
    before, after = (rows[arm] for arm in pair)
    states = Counter((before[i][metric], after[i][metric]) for i in ids)
    gains, losses = states[False, True], states[True, False]
    # 双侧精确 McNemar，条件于翻转题数，零假设下改善和退化等可能。
    n = gains + losses
    tail = sum(math.comb(n, k) for k in range(min(gains, losses) + 1))
    return {"gains": gains, "losses": losses, "bothRight": states[True, True],
            "bothWrong": states[False, False], "deltaPp": 100 * (gains - losses) / len(ids),
            "pExact": min(1.0, 2 * tail / (1 << n))}


def paired_interval(stats):
    """按题有放回抽样，题目顺序不影响差值分布。所有差值相同时不报告退化区间。"""
    diffs = [-1] * stats["losses"] + [1] * stats["gains"] + [0] * (stats["bothRight"] + stats["bothWrong"])
    if len(set(diffs)) == 1:
        return None
    n = len(diffs)
    rng = random.Random(20261229)
    samples = sorted(sum(rng.choices(diffs, k=n)) for _ in range(20_000))
    return [100 * samples[round((len(samples) - 1) * p)] / n for p in (0.025, 0.975)]


def slice_stats(rows, ids, metric="ex"):
    return {"n": len(ids), "correct": {a: sum(rows[a][i][metric] for i in ids) for a in ARMS},
            "pairs": {p: paired(rows, ids, p, metric) for p in PAIRS}}


def reference_overlap(q, row):
    """只提示可核查的文本重合，不能据此断言泄漏或模型照抄。"""
    def normalize(s):
        return re.sub(r"[\s\x60]+", "", s).strip(";").casefold()

    evidence = normalize(row.get("recalledEvidence", ""))
    for sql in [q["gold_sql"], *q.get("alt_sqls", [])]:
        fragment = normalize(sql)
        if fragment and re.search(re.escape(fragment) + r"(?![a-z0-9_])", evidence):
            return True
    return False


def signals(q, row, retrieval):
    clues = []
    if row.get("exception"):
        clues.append("exception")
    if retrieval:
        if "recalledEvidence" not in row:
            clues.append("retrievalUnavailable")
        elif not has_retrieval(row):
            clues.append("emptyRetrieval")
        elif reference_overlap(q, row):
            clues.append("referenceSqlInEvidence")
    if row.get("recallFullHit") is False:
        clues.append("recallMiss")
    if row.get("selectFullHit") is False and not row.get("enrichedFullHit"):
        clues.append("selectionMiss")
    if row.get("execError"):
        clues.append("executionError")
    if row["ex"] and not row["exStrict"]:
        clues.append("relaxedOnly")
    if row["exApprox"] and not row["ex"]:
        clues.append("approxOnly")
    return clues


def case_detail(q, group, include_text):
    detail = {"id": q["id"], "hasHint": has_hint(q), "tags": q.get("tags", []), "arms": {}}
    if include_text:
        detail["question"] = q["question"]
        detail["hint"] = q.get("evidence", "")
        detail["references"] = [q["gold_sql"], *q.get("alt_sqls", [])]
    for arm, row in group.items():
        clues = signals(q, row, ARMS[arm][1])
        info = {k: row.get(k) for k in (*METRICS, "failStage", "recallFullHit", "selectFullHit")}
        info.update(retrieved=has_retrieval(row), signals=clues)
        if include_text:
            for key in ("selectedTables", "sql", "execError", "exception", "recalledEvidence"):
                if key in row:
                    info[key] = row[key]
        detail["arms"][arm] = info
    detail["transitions"] = {a + b: TRANSITIONS[group[a]["ex"], group[b]["ex"]] for a, b in PAIRS}
    return detail


def flip_stages(cases, pair):
    """对改善题查看基线失败在哪一步，对退化题查看处理组失败在哪一步。"""
    out = {}
    for direction, arm in zip(("gain", "loss"), pair):
        failures = defaultdict(list)
        for case in cases:
            if case["transitions"][pair] == direction:
                stage = case["arms"][arm]["failStage"] or "unknown"
                failures[stage].append(case["id"])
        out[direction] = dict(failures)
    return out


def analyze(questions, sources, reports, include_text=False):
    require(len(reports) == 4, "需要 A、B、C、D 四份报告")
    expected_labels = labels(questions)
    rows = {a: index_rows(a, r, questions, expected_labels[a]) for a, r in zip(ARMS, reports)}
    for key in (*CONTROLS, "embeddingModel", "vectorStore", "temperature", "corpusDigest"):
        require(all(r["run"].get(key) == reports[0]["run"].get(key) for r in reports), f"四组 {key} 不一致")
    ids = list(questions)
    groups = defaultdict(list)
    cases = []
    overlaps, exceptions = [], []
    for i, q in questions.items():
        groups["有提示" if has_hint(q) else "无提示"].append(i)
        groups["题集/" + sources[i]].append(i)
        groups["难度/" + str(q.get("difficulty", "?"))].append(i)
        for tag in sorted(set(q.get("tags", []))):
            groups["标签/" + tag].append(i)
        group = {a: rows[a][i] for a in ARMS}
        detail = case_detail(q, group, include_text)
        if any("referenceSqlInEvidence" in x["signals"] for x in detail["arms"].values()):
            overlaps.append(i)
        if any(r.get("exception") for r in group.values()):
            exceptions.append(i)
        if not all(r["exStrict"] for r in group.values()):
            cases.append(detail)
    if 0 < len(overlaps) < len(ids):
        groups["排除检索结果含参考 SQL"] = [i for i in ids if i not in overlaps]
    if 0 < len(exceptions) < len(ids):
        groups["排除任一组异常"] = [i for i in ids if i not in exceptions]
    # 没有提示时开关提示应当等价。同一问题的知识检索也不应受到题集提示影响。
    drift = {p: [i for i in groups.get("无提示", []) if rows[p[0]][i]["ex"] != rows[p[1]][i]["ex"]]
             for p in ("AB", "CD")}
    drift["retrieval"] = [i for i in ids if rows["C"][i].get("recalledEvidence") !=
                          rows["D"][i].get("recalledEvidence")]
    summary = {
        "questionSet": question_digest(questions),
        "metrics": {m: slice_stats(rows, ids, m) for m in METRICS},
        "flipStages": {pair: flip_stages(cases, pair) for pair in PAIRS},
        "slices": {name: slice_stats(rows, members) for name, members in groups.items()},
        "retrieved": {a: sum(map(has_retrieval, rows[a].values())) for a in "CD"},
        "failStages": {a: dict(Counter(r.get("failStage") or "unknown" for r in by_id.values()
                                       if not r["ex"])) for a, by_id in rows.items()},
        "referenceSqlInEvidence": overlaps, "exceptions": exceptions, "drift": drift,
    }
    for pair_stats in summary["metrics"]["ex"]["pairs"].values():
        pair_stats["bootstrap95Pp"] = paired_interval(pair_stats)
    return summary, cases


def escaped(text):
    return re.sub(r"\s+", " ", text).replace("|", r"\|").replace("<", "&lt;").replace(">", "&gt;")


def markdown(summary):
    lines = ["# RAG 四组配对评测", "",
             "A 关闭两项，B 只用题集提示，C 只用知识检索，D 同时开启。",
             "下表为通过题数。检索净变化以百分点计，括号内为改善题数和退化题数。", "",
             "| 口径 | 题数 | A | B | C | D | C − A | D − B |",
             "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for name, stats in [*summary["metrics"].items(), *summary["slices"].items()]:
        cells = [escaped(name), str(stats["n"]), *[str(stats["correct"][a]) for a in ARMS]]
        for pair in ("AC", "BD"):
            s = stats["pairs"][pair]
            cells.append(f"{s['deltaPp']:+.2f}（+{s['gains']} / −{s['losses']}）")
        lines.append("| " + " | ".join(cells) + " |")
    lines += ["", "## 主指标 EX", "",
              "| 对照 | 都正确 | 改善 | 退化 | 都错误 | 净变化（百分点） | 95% 配对区间 | 双侧精确 McNemar p |",
              "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |"]
    for (a, b), s in summary["metrics"]["ex"]["pairs"].items():
        interval = s["bootstrap95Pp"]
        ci = "至".join(f"{v:+.2f}" for v in interval) if interval else "—"
        lines.append(f"| {b} − {a} | {s['bothRight']} | {s['gains']} | {s['losses']} | "
                     f"{s['bothWrong']} | {s['deltaPp']:+.2f} | {ci} | {s['pExact']:.4g} |")
    lines += ["", "## 开关检索前后 EX 发生变化的题", "",
              "改善时列出原组的失败阶段，退化时列出开启检索后的失败阶段。", "",
              "| 对照 | 变化 | 失败阶段 | 题数 | 题号 |", "| --- | --- | --- | ---: | --- |"]
    for pair in ("AC", "BD"):
        for direction, name in (("loss", "退化"), ("gain", "改善")):
            for stage, ids in sorted(summary["flipStages"][pair][direction].items()):
                lines.append(f"| {pair[1]} − {pair[0]} | {name} | {escaped(stage)} | {len(ids)} | "
                             f"{escaped('、'.join(ids))} |")
    counts, drift = summary["retrieved"], summary["drift"]
    lines += ["", "## 复核", "",
              f"- 检索文本非空且不为“无”的题数为 C {counts['C']} 题、D {counts['D']} 题。",
              f"- C、D 检索文本不同的有 {len(drift['retrieval'])} 题。无提示题中 A、B 的 EX 有 "
              f"{len(drift['AB'])} 题不同，C、D 有 {len(drift['CD'])} 题不同。",
              f"- 检索文本含参考 SQL 的有 {len(summary['referenceSqlInEvidence'])} 题。"
              f"任一组异常的有 {len(summary['exceptions'])} 题，异常按失败计。",
              "- 各标签可以重叠。小样本分组仅供排查。检索命中、失败阶段和 SQL 文本重合都不能单独证明因果关系。",
              "- summary.json 保留逐组失败统计与需复核的题号。bad-cases.jsonl 每行一题，含至少一组严格匹配失败的样本。"]
    return "\n".join(lines) + "\n"


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["prepare", "report"])
    parser.add_argument("--questions", nargs="+", required=True, type=Path, help="原题 JSONL，可指定多个文件")
    parser.add_argument("--reports", nargs=4, type=Path, metavar=("A", "B", "C", "D"), help="按 A B C D 传入 report.json")
    parser.add_argument("--include-text", action="store_true", help="将原题、SQL、检索文本和异常写入本地案例文件")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        questions, sources = read_questions(args.questions)
        if args.action == "prepare":
            require(not args.reports and not args.include_text, "prepare 不接受报告或 --include-text")
            prepare(questions, args.out)
            return
        require(args.reports, "report 需要 --reports A B C D")
        reports = [json.loads(p.read_text(encoding="utf-8-sig")) for p in args.reports]
        summary, cases = analyze(questions, sources, reports, args.include_text)
        inputs = {p.resolve() for p in args.questions + args.reports}
        for name in ("summary.json", "summary.md", "bad-cases.jsonl"):
            require((args.out / name).resolve() not in inputs, f"{name} 会覆盖输入文件")
        args.out.mkdir(parents=True, exist_ok=True)
        summary_json = json.dumps(summary, ensure_ascii=False, indent=2) + "\n"
        (args.out / "summary.json").write_text(summary_json, encoding="utf-8")
        (args.out / "summary.md").write_text(markdown(summary), encoding="utf-8")
        (args.out / "bad-cases.jsonl").write_text("".join(dump(c) + "\n" for c in cases), encoding="utf-8")
        print(f"已比较 {len(questions)} 题，输出 {len(cases)} 条案例到 {args.out}")
    except (ValueError, OSError) as exc:
        parser.error(str(exc))


if __name__ == "__main__":
    main()
