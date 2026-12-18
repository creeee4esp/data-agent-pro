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
"""通过 Langfuse 自带的 MCP 接口（/api/public/mcp，项目 API Key 认证）建一个 DataAgent 概览看板。

先用 queryMetrics 校验每个查询能返回数据，再保存组件、建看板。重复运行会再建一个新看板（不覆盖）。
环境变量：LF_PK、LF_SK（项目 public / secret key），LF_HOST（默认 http://localhost:3001）。
加 --dry-run 只校验查询、不写入。需要 Langfuse v4（自带 MCP 接口），只用标准库。
"""
import base64
import json
import os
import sys
import urllib.request
from datetime import datetime, timedelta, timezone

HOST = os.environ.get("LF_HOST", "http://localhost:3001").rstrip("/")
AUTH = base64.b64encode(f"{os.environ['LF_PK']}:{os.environ['LF_SK']}".encode()).decode()
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def call(name, args):
    body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": name, "arguments": args}}
    req = urllib.request.Request(HOST + "/api/public/mcp", data=json.dumps(body).encode(),
                                 headers={"Authorization": "Basic " + AUTH, "Content-Type": "application/json",
                                          "Accept": "application/json, text/event-stream"})
    raw = OPENER.open(req, timeout=60).read().decode()
    if "data:" in raw:
        raw = [line[5:].strip() for line in raw.splitlines() if line.startswith("data:")][-1]
    resp = json.loads(raw)
    if "error" in resp:
        raise RuntimeError(f"{name}: {resp['error']}")
    result = resp["result"]
    text = "".join(c.get("text", "") for c in result.get("content", []))
    if result.get("isError"):
        raise RuntimeError(f"{name}: {text[:600]}")
    return json.loads(text) if text.strip().startswith(("{", "[")) else text


def s(column, op, value):
    return {"type": "string", "column": column, "operator": op, "value": value}


GEN = s("type", "=", "GENERATION")
NODES = s("name", "ends with", "_NODE")
RUNS = s("name", "=", "graph-stream")


def q(qid, label, metrics, filters, dims=(), hidden=False):
    query = {"id": qid, "label": label, "view": "observations",
             "metrics": [{"id": m[0], "measure": m[1], "aggregation": m[2], "label": m[3]} for m in metrics],
             "dimensions": [{"field": d} for d in dims], "filters": list(filters)}
    if hidden:
        query["hidden"] = True
    return query


def chart(title, desc, chart_type, queries, **display):
    return {"schemaVersion": 1, "kind": "multiQuery",
            "config": {"title": title, "description": desc, "queries": queries,
                       "display": dict({"chartType": chart_type}, **display)}}


WIDGETS = [
    ("intro", {"schemaVersion": 1, "kind": "markdown", "config": {"title": "", "content": (
        "## DataAgent 概览\n"
        "- **提问**：根 span `graph-stream`，一次提问一个\n"
        "- **节点**：名字以 `_NODE` 结尾的 span\n"
        "- **模型调用**：类型为 GENERATION 的 `llm`，token 和费用只记在这里\n"
        "- 费用要先在 Settings → Model Definitions 给 `deepseek-flash` 配价格，否则为 0")}}, 12, 3),
    ("runs", chart("提问次数", "graph-stream 根 span 的数量", "NUMBER",
                   [q("A", "提问", [("count", "count", "count", "提问次数")], [RUNS])]), 3, 4),
    ("tokens_total", chart("Token 合计", "所有模型调用的 total tokens", "NUMBER",
                           [q("A", "模型调用", [("tokens", "totalTokens", "sum", "token")], [GEN])]), 3, 4),
    ("llm_calls", chart("模型调用次数", "GENERATION 的数量", "NUMBER",
                        [q("A", "模型调用", [("count", "count", "count", "次数")], [GEN])]), 3, 4),
    ("cost_total", chart("费用合计", "所有模型调用的 total cost（配好价格后才有值）", "NUMBER",
                         [q("A", "模型调用", [("cost", "totalCost", "sum", "费用")], [GEN])]), 3, 4),
    ("tokens_trend", chart("Token 消耗趋势", "按时间统计模型调用的输入 / 输出 token", "BAR_TIME_SERIES",
                           [q("A", "模型调用", [("input", "inputTokens", "sum", "输入 token"),
                                                ("output", "outputTokens", "sum", "输出 token")], [GEN])],
                           timeBuckets="dashboard", legend=True), 6, 6),
    ("run_latency", chart("提问耗时", "一次提问从开始到结束的耗时（P50 / P95）", "LINE_TIME_SERIES",
                          [q("A", "提问", [("p50", "latency", "p50", "P50"), ("p95", "latency", "p95", "P95")],
                             [RUNS])], timeBuckets="dashboard", legend=True), 6, 6),
    ("node_latency", chart("各节点耗时 P95", "每个节点的 P95 耗时，找最慢的节点", "HORIZONTAL_BAR",
                           [q("A", "节点", [("p95", "latency", "p95", "P95 耗时")], [NODES], dims=["name"])],
                           showValueLabels=True), 6, 8),
    ("node_count", chart("各节点执行次数", "节点被执行的次数（含重试）", "HORIZONTAL_BAR",
                         [q("A", "节点", [("count", "count", "count", "次数")], [NODES], dims=["name"])],
                         showValueLabels=True), 6, 8),
    ("errors", chart("出错的步骤", "level = ERROR 的步骤数量，按名字分组", "VERTICAL_BAR",
                     [q("A", "出错", [("count", "count", "count", "出错次数")], [s("level", "=", "ERROR")],
                        dims=["name"])], showValueLabels=True), 6, 6),
    ("by_model", chart("按模型统计 token", "不同模型的 token 消耗", "PIE",
                       [q("A", "模型调用", [("tokens", "totalTokens", "sum", "token")], [GEN],
                          dims=["providedModelName"])]), 6, 6),
]


def validate(definition, start, end):
    """用 queryMetrics 执行组件里的每个查询，返回各查询的行数。"""
    counts = []
    time_series = definition["config"]["display"]["chartType"].endswith("TIME_SERIES")
    for query in definition["config"]["queries"]:
        args = {"view": query["view"], "dimensions": query["dimensions"], "filters": query["filters"],
                "metrics": [{"measure": m["measure"], "aggregation": m["aggregation"]} for m in query["metrics"]],
                "fromTimestamp": start, "toTimestamp": end}
        if time_series:
            args["timeDimension"] = {"granularity": "auto"}
        result = call("queryMetrics", args)
        rows = result.get("data", result) if isinstance(result, dict) else result
        counts.append(len(rows) if isinstance(rows, list) else rows)
    return counts


def main():
    end = datetime.now(timezone.utc)
    start = end - timedelta(days=7)
    iso = lambda t: t.strftime("%Y-%m-%dT%H:%M:%SZ")  # noqa: E731
    # 先全部校验，任何一个查询失败就不写入
    for key, definition, _, _ in WIDGETS:
        if definition["kind"] == "multiQuery":
            print(f"validate {key}: rows per query = {validate(definition, iso(start), iso(end))}")
    if "--dry-run" in sys.argv:
        return
    placements, y, x, row_h = [], 0, 0, 0
    for key, definition, width, height in WIDGETS:
        saved = call("saveDashboardWidget", {"definition": definition})
        widget_id = saved.get("id") or saved.get("widget", {}).get("id")
        if not widget_id:
            raise RuntimeError(f"no widget id for {key}: {str(saved)[:300]}")
        if x + width > 12:
            x, y, row_h = 0, y + row_h, 0
        placements.append({"type": "widget", "id": key, "widgetId": widget_id, "x": x, "y": y,
                           "width": width, "height": height})
        x, row_h = x + width, max(row_h, height)
        print(f"saved {key}: {widget_id}")
    dashboard = call("createDashboard", {"name": "DataAgent 概览",
                                         "description": "提问、节点、模型调用的数量、耗时、token 和费用",
                                         "definition": {"widgets": placements}})
    print("dashboard:", json.dumps(dashboard, ensure_ascii=False)[:600])


if __name__ == "__main__":
    try:
        main()
    except RuntimeError as e:
        print("FAILED:", e)
        sys.exit(1)
