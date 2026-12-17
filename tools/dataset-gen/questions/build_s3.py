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

"""生成 S3 题集 questions/s3.jsonl：在 s2 之外新增的 50 道题（不改 s2，已有评测数字仍以 s2 为准）。

题目由 AI 编写；每道题的 gold_sql 和 alt_sqls 都由 validate_questions.py 在库里执行校验
（能执行、结果非空、alt 与 gold 结果一致）。口径与 s2 一致：
- GMV / 销售额 = 已支付订单（pay_time 不为空）的明细金额之和，按下单时间统计；
- "2025年" 用半开区间 [2025-01-01, 2026-01-01)。
运行：python questions/build_s3.py
"""
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
Y = lambda col: f"{col} >= '2025-01-01' AND {col} < '2026-01-01'"  # noqa: E731
MONTHS = "stat_month BETWEEN '2025-01' AND '2025-12'"
GMV_EVIDENCE = "GMV = 已支付订单（pay_time 不为空）的明细金额之和，按下单时间统计"
SALES_EVIDENCE = "销售额 / 销量只统计已支付订单（pay_time 不为空），按下单时间统计"


def q(qid, question, gold, tables, difficulty, tags, evidence="", alts=(), order=False):
    return {"id": qid, "question": question, "evidence": evidence, "gold_sql": gold, "alt_sqls": list(alts),
            "tables": tables, "columns": [], "difficulty": difficulty, "tags": tags, "order_matters": order}


QUESTIONS = [
    # ---------- 取值匹配 ----------
    q("s3-001", "2025年用微信支付的金额一共是多少？",
      f"SELECT SUM(pay_amt) FROM pay_order WHERE pay_channel = 'wechat' AND {Y('pay_time')}",
      ["pay_order"], "L1", ["value_match"],
      alts=[f"SELECT SUM(pay_amt) FROM ads_pay_channel_monthly WHERE pay_channel = 'wechat' AND {MONTHS}"]),
    q("s3-002", "女性用户有多少人？", "SELECT COUNT(*) FROM user_info WHERE gender = 'F'",
      ["user_info"], "L1", ["value_match"]),
    q("s3-003", "2025年申请的、因为发错货而退款的金额一共是多少？",
      f"SELECT SUM(refund_amount) FROM pay_refund WHERE refund_reason = 'wrong_item' AND {Y('apply_time')}",
      ["pay_refund"], "L1", ["value_match", "time_reasoning"]),
    q("s3-004", "京东物流承运、并且已经签收的物流单有多少？",
      "SELECT COUNT(*) FROM lgs_shipment WHERE carrier = 'jd' AND sign_time IS NOT NULL",
      ["lgs_shipment"], "L1", ["value_match"]),
    q("s3-005", "黄金会员有多少人？", "SELECT COUNT(*) FROM user_info WHERE member_level = 3",
      ["user_info"], "L1", ["value_match"]),
    q("s3-006", "无门槛券一共被使用了多少次？",
      "SELECT COUNT(*) FROM mkt_coupon_receive r JOIN mkt_coupon c ON c.coupon_id = r.coupon_id "
      "WHERE c.coupon_type = 'no_threshold' AND r.use_status = 'used'",
      ["mkt_coupon_receive", "mkt_coupon"], "L2", ["value_match"],
      alts=["SELECT SUM(used_cnt) FROM ads_coupon_usage_monthly WHERE coupon_type = 'no_threshold'"]),
    q("s3-007", "现在还有多少订单处于待支付状态？", "SELECT COUNT(*) FROM trade_order WHERE order_status = 'created'",
      ["trade_order"], "L1", ["value_match"]),
    q("s3-008", "已经下架的商品有多少个？", "SELECT COUNT(*) FROM item_sku WHERE sku_status = 'off_shelf'",
      ["item_sku"], "L1", ["value_match"]),
    q("s3-009", "标签为“家”的默认收货地址有多少个？",
      "SELECT COUNT(*) FROM user_address WHERE address_tag = 'home' AND is_default = 1",
      ["user_address"], "L1", ["value_match"]),
    q("s3-010", "2025年通过网页端访问商品页一共多少次？",
      f"SELECT COUNT(*) FROM log_visit WHERE channel = 'web' AND {Y('visit_time')}",
      ["log_visit"], "L1", ["value_match", "ambiguous_table"],
      alts=["SELECT COUNT(*) FROM dwd_traffic_visit_di WHERE channel = 'web' "
            "AND visit_date BETWEEN '2025-01-01' AND '2025-12-31'"]),

    # ---------- 指标口径 ----------
    q("s3-011", "2025年有优惠的订单，平均每单优惠了多少钱？",
      f"SELECT ROUND(AVG(discount_amt), 2) FROM trade_order WHERE discount_amt > 0 AND {Y('order_time')}",
      ["trade_order"], "L2", ["metric"]),
    q("s3-012", "2025年被取消的订单占全部订单的百分比是多少？",
      f"SELECT ROUND(SUM(order_status = 'cancelled') / COUNT(*) * 100, 2) FROM trade_order WHERE {Y('order_time')}",
      ["trade_order"], "L2", ["metric"]),
    q("s3-013", "2025年平均每笔订单买了几件商品？",
      "SELECT ROUND(SUM(i.qty) / COUNT(DISTINCT o.order_id), 2) FROM trade_order o "
      f"JOIN trade_order_item i ON i.order_id = o.order_id WHERE {Y('o.order_time')}",
      ["trade_order", "trade_order_item"], "L2", ["metric"]),
    q("s3-014", "有收货地址的用户，平均每人有几个地址？",
      "SELECT ROUND(COUNT(*) / COUNT(DISTINCT user_id), 2) FROM user_address",
      ["user_address"], "L2", ["metric"]),
    q("s3-015", "每个支付渠道平均每笔支付多少钱？",
      "SELECT pay_channel, ROUND(AVG(pay_amt), 2) FROM pay_order GROUP BY pay_channel",
      ["pay_order"], "L2", ["metric"]),
    q("s3-016", "已完成的退款，从申请到完成平均用了多少小时？",
      "SELECT ROUND(AVG(TIMESTAMPDIFF(HOUR, apply_time, finish_time)), 2) FROM pay_refund "
      "WHERE finish_time IS NOT NULL",
      ["pay_refund"], "L2", ["metric"]),
    q("s3-017", "2025年完成的退款金额，占2025年GMV的百分比是多少？",
      "SELECT ROUND((SELECT SUM(refund_amount) FROM pay_refund WHERE "
      f"{Y('finish_time')}) / (SELECT SUM(i.item_amount) FROM trade_order o JOIN trade_order_item i "
      f"ON i.order_id = o.order_id WHERE o.pay_time IS NOT NULL AND {Y('o.order_time')}) * 100, 2)",
      ["pay_refund", "trade_order", "trade_order_item"], "L3", ["metric"],
      evidence="退款金额按退款完成时间统计；" + GMV_EVIDENCE),
    q("s3-018", "商品评价的好评率是多少？",
      "SELECT ROUND(SUM(rating >= 4) / COUNT(*) * 100, 2) FROM item_review",
      ["item_review"], "L1", ["metric"], evidence="好评 = 4 星及以上；好评率用百分比表示"),
    q("s3-019", "在售商品的平均售价是多少？",
      "SELECT ROUND(AVG(price), 2) FROM item_sku WHERE sku_status = 'on_sale'",
      ["item_sku"], "L1", ["metric", "value_match"]),
    q("s3-020", "2025年平均每个支付买家下了几笔已支付订单？",
      f"SELECT ROUND(COUNT(*) / COUNT(DISTINCT buyer_id), 2) FROM trade_order WHERE pay_time IS NOT NULL "
      f"AND {Y('order_time')}",
      ["trade_order"], "L2", ["metric"]),

    # ---------- 多跳 ----------
    q("s3-021", "2025年各大区仓库发出的订单，实付金额合计分别是多少？",
      "SELECT w.region, SUM(o.pay_amount) FROM lgs_shipment s JOIN lgs_warehouse w ON w.warehouse_id = s.warehouse_id "
      f"JOIN trade_order o ON o.order_id = s.ord_no WHERE {Y('s.ship_time')} GROUP BY w.region",
      ["lgs_shipment", "lgs_warehouse", "trade_order"], "L3", ["multi_hop"]),
    q("s3-022", "A级品牌的商品，评价平均分是多少？",
      "SELECT ROUND(AVG(r.rating), 2) FROM item_review r JOIN item_sku s ON s.sku_id = r.sku_id "
      "JOIN item_brand b ON b.brand_name = s.brand_name WHERE b.brand_level = 'A'",
      ["item_review", "item_sku", "item_brand"], "L3", ["multi_hop", "metric"]),
    q("s3-023", "2025年买过美妆个护类商品的用户有多少人？",
      "SELECT COUNT(DISTINCT o.buyer_id) FROM trade_order o JOIN trade_order_item i ON i.order_id = o.order_id "
      "JOIN item_sku s ON s.sku_id = i.sku_id JOIN item_category c2 ON c2.category_id = s.category_id "
      "JOIN item_category c1 ON c1.category_id = c2.parent_id WHERE c1.category_name = '美妆个护' "
      f"AND o.pay_time IS NOT NULL AND {Y('o.order_time')}",
      ["trade_order", "trade_order_item", "item_sku", "item_category"], "L4", ["multi_hop", "value_match"],
      evidence="买过 = 有已支付订单；美妆个护为一级品类"),
    q("s3-024", "每个一级品类下有多少个在售商品？",
      "SELECT c1.category_name, COUNT(*) FROM item_sku s JOIN item_category c2 ON c2.category_id = s.category_id "
      "JOIN item_category c1 ON c1.category_id = c2.parent_id WHERE s.sku_status = 'on_sale' "
      "GROUP BY c1.category_name",
      ["item_sku", "item_category"], "L3", ["multi_hop"],
      alts=["SELECT category1_name, COUNT(*) FROM dim_sku WHERE sku_status = 'on_sale' GROUP BY category1_name"]),
    q("s3-025", "写过评价的用户里，各会员等级分别有多少人？",
      "SELECT u.member_level, COUNT(DISTINCT u.user_id) FROM item_review r JOIN user_info u ON u.user_id = r.user_id "
      "GROUP BY u.member_level",
      ["item_review", "user_info"], "L2", ["multi_hop"]),
    q("s3-026", "用过优惠券的订单，按支付渠道统计各有多少单？",
      "SELECT p.pay_channel, COUNT(DISTINCT p.order_id) FROM mkt_coupon_receive r JOIN pay_order p "
      "ON p.order_id = r.used_order_id WHERE r.use_status = 'used' GROUP BY p.pay_channel",
      ["mkt_coupon_receive", "pay_order"], "L3", ["multi_hop"]),
    q("s3-027", "申请过售后的订单明细，按商品品牌统计各有多少条？",
      "SELECT s.brand_name, COUNT(*) FROM aftersale_order a JOIN trade_order_item i ON i.id = a.order_item_id "
      "JOIN item_sku s ON s.sku_id = i.sku_id GROUP BY s.brand_name",
      ["aftersale_order", "trade_order_item", "item_sku"], "L3", ["multi_hop"]),
    q("s3-028", "2025年每个仓库发出了多少件商品？显示仓库名称",
      "SELECT w.warehouse_name, SUM(i.qty) FROM lgs_shipment s JOIN lgs_warehouse w ON w.warehouse_id = s.warehouse_id "
      f"JOIN trade_order_item i ON i.order_id = s.ord_no WHERE {Y('s.ship_time')} GROUP BY w.warehouse_name",
      ["lgs_shipment", "lgs_warehouse", "trade_order_item"], "L3", ["multi_hop"]),
    q("s3-029", "2025年有多少订单的收货省份和买家的常住省份不一样？",
      "SELECT COUNT(*) FROM trade_order o JOIN user_info u ON u.user_id = o.buyer_id "
      f"WHERE o.receiver_province <> u.province AND {Y('o.order_time')}",
      ["trade_order", "user_info"], "L2", ["multi_hop"]),
    q("s3-030", "2025年浏览量最高的5个品牌是哪些？",
      "SELECT s.brand_name, COUNT(*) AS pv FROM log_visit v JOIN item_sku s ON s.sku_id = v.sku_id "
      f"WHERE {Y('v.visit_time')} GROUP BY s.brand_name ORDER BY pv DESC, s.brand_name LIMIT 5",
      ["log_visit", "item_sku"], "L3", ["multi_hop", "ambiguous_table"], order=True,
      alts=["SELECT brand_name, COUNT(*) AS pv FROM dwd_traffic_visit_di WHERE visit_date BETWEEN '2025-01-01' "
            "AND '2025-12-31' GROUP BY brand_name ORDER BY pv DESC, brand_name LIMIT 5"]),
    q("s3-031", "发生过退款的订单，买家里有多少是钻石会员？",
      "SELECT COUNT(DISTINCT u.user_id) FROM pay_refund r JOIN trade_order o ON o.order_id = r.order_id "
      "JOIN user_info u ON u.user_id = o.buyer_id WHERE u.member_level = 5",
      ["pay_refund", "trade_order", "user_info"], "L3", ["multi_hop", "value_match"]),
    q("s3-032", "2025年发货的订单，按收货省份统计平均配送多少小时（只算已签收）？",
      "SELECT o.receiver_province, ROUND(AVG(TIMESTAMPDIFF(HOUR, s.ship_time, s.sign_time)), 2) FROM lgs_shipment s "
      "JOIN trade_order o ON o.order_id = s.ord_no WHERE s.sign_time IS NOT NULL "
      f"AND {Y('s.ship_time')} GROUP BY o.receiver_province",
      ["lgs_shipment", "trade_order"], "L3", ["multi_hop", "metric"]),
    q("s3-033", "被下单次数最多的商品（按订单明细条数算）属于哪个二级品类？",
      "SELECT c.category_name FROM (SELECT sku_id, COUNT(*) AS cnt FROM trade_order_item GROUP BY sku_id "
      "ORDER BY cnt DESC, sku_id LIMIT 1) t JOIN item_sku s ON s.sku_id = t.sku_id "
      "JOIN item_category c ON c.category_id = s.category_id",
      ["trade_order_item", "item_sku", "item_category"], "L3", ["multi_hop"]),

    # ---------- 时间推理 ----------
    q("s3-034", "2025年每个季度分别有多少订单？",
      f"SELECT QUARTER(order_time) AS q, COUNT(*) FROM trade_order WHERE {Y('order_time')} GROUP BY q",
      ["trade_order"], "L2", ["time_reasoning"]),
    q("s3-035", "2025年哪个月的GMV最高？",
      "SELECT DATE_FORMAT(o.order_time, '%Y-%m') AS m FROM trade_order o JOIN trade_order_item i "
      f"ON i.order_id = o.order_id WHERE o.pay_time IS NOT NULL AND {Y('o.order_time')} "
      "GROUP BY m ORDER BY SUM(i.item_amount) DESC, m LIMIT 1",
      ["trade_order", "trade_order_item"], "L2", ["time_reasoning", "metric", "ambiguous_table"],
      evidence=GMV_EVIDENCE,
      alts=[f"SELECT stat_month FROM ads_trade_gmv_monthly WHERE {MONTHS} ORDER BY gmv DESC, stat_month LIMIT 1"]),
    q("s3-036", "2025年元旦当天的支付金额是多少？",
      "SELECT SUM(pay_amt) FROM pay_order WHERE pay_time >= '2025-01-01' AND pay_time < '2025-01-02'",
      ["pay_order"], "L1", ["time_reasoning", "value_match"],
      alts=["SELECT SUM(pay_amt) FROM dwd_trade_pay_di WHERE pay_date = '2025-01-01'"]),
    q("s3-037", "2025年下半年新注册了多少用户？",
      "SELECT COUNT(*) FROM user_info WHERE register_time >= '2025-07-01' AND register_time < '2026-01-01'",
      ["user_info"], "L1", ["time_reasoning"]),
    q("s3-038", "2025年最后一周（12月25日到31日）一共有多少笔退款申请？",
      "SELECT COUNT(*) FROM pay_refund WHERE apply_time >= '2025-12-25' AND apply_time < '2026-01-01'",
      ["pay_refund"], "L1", ["time_reasoning"]),
    q("s3-039", "2025年每个月的客单价是多少？按月份排",
      "SELECT DATE_FORMAT(order_time, '%Y-%m') AS m, ROUND(SUM(pay_amount) / COUNT(*), 2) FROM trade_order "
      f"WHERE pay_time IS NOT NULL AND {Y('order_time')} GROUP BY m ORDER BY m",
      ["trade_order"], "L3", ["time_reasoning", "metric"], order=True,
      evidence="客单价 = 已支付订单的实付金额之和 / 已支付订单数，按下单时间统计"),
    q("s3-040", "2025年3月的订单比2月多了多少单？",
      "SELECT SUM(order_time >= '2025-03-01' AND order_time < '2025-04-01') "
      "- SUM(order_time >= '2025-02-01' AND order_time < '2025-03-01') FROM trade_order",
      ["trade_order"], "L3", ["time_reasoning"]),
    q("s3-041", "2025年之前注册的用户有多少？", "SELECT COUNT(*) FROM user_info WHERE register_time < '2025-01-01'",
      ["user_info"], "L1", ["time_reasoning"]),
    q("s3-042", "2025年每个月领取了多少张优惠券？",
      "SELECT DATE_FORMAT(receive_time, '%Y-%m') AS m, COUNT(*) FROM mkt_coupon_receive "
      f"WHERE {Y('receive_time')} GROUP BY m",
      ["mkt_coupon_receive"], "L2", ["time_reasoning", "ambiguous_table"],
      alts=[f"SELECT stat_month, SUM(receive_cnt) FROM ads_coupon_usage_monthly WHERE {MONTHS} GROUP BY stat_month"]),

    # ---------- 分层表歧义 ----------
    q("s3-043", "2025年各一级品类卖出了多少件商品？",
      "SELECT c1.category_name, SUM(i.qty) FROM trade_order o JOIN trade_order_item i ON i.order_id = o.order_id "
      "JOIN item_sku s ON s.sku_id = i.sku_id JOIN item_category c2 ON c2.category_id = s.category_id "
      "JOIN item_category c1 ON c1.category_id = c2.parent_id "
      f"WHERE o.pay_time IS NOT NULL AND {Y('o.order_time')} GROUP BY c1.category_name",
      ["trade_order", "trade_order_item", "item_sku", "item_category"], "L3", ["ambiguous_table", "multi_hop"],
      evidence=SALES_EVIDENCE,
      alts=[f"SELECT category1_name, SUM(item_qty) FROM ads_trade_cate1_sales_monthly WHERE {MONTHS} "
            "GROUP BY category1_name"]),
    q("s3-044", "2025年各支付渠道分别有多少笔支付？",
      f"SELECT pay_channel, COUNT(*) FROM pay_order WHERE {Y('pay_time')} GROUP BY pay_channel",
      ["pay_order"], "L1", ["ambiguous_table"],
      alts=[f"SELECT pay_channel, SUM(pay_cnt) FROM ads_pay_channel_monthly WHERE {MONTHS} GROUP BY pay_channel"]),
    q("s3-045", "2025年每个月有多少个支付买家？",
      "SELECT DATE_FORMAT(order_time, '%Y-%m') AS m, COUNT(DISTINCT buyer_id) FROM trade_order "
      f"WHERE pay_time IS NOT NULL AND {Y('order_time')} GROUP BY m",
      ["trade_order"], "L2", ["ambiguous_table", "time_reasoning"],
      evidence="支付买家 = 有已支付订单的买家，按下单月份统计",
      alts=[f"SELECT stat_month, paid_buyer_cnt FROM ads_trade_gmv_monthly WHERE {MONTHS}"]),
    q("s3-046", "2025年GMV最高的一天是哪天？",
      "SELECT DATE(o.order_time) AS d FROM trade_order o JOIN trade_order_item i ON i.order_id = o.order_id "
      f"WHERE o.pay_time IS NOT NULL AND {Y('o.order_time')} GROUP BY d ORDER BY SUM(i.item_amount) DESC, d LIMIT 1",
      ["trade_order", "trade_order_item"], "L2", ["ambiguous_table", "time_reasoning"],
      evidence=GMV_EVIDENCE,
      alts=["SELECT stat_date FROM ads_trade_gmv_daily WHERE stat_date BETWEEN '2025-01-01' AND '2025-12-31' "
            "ORDER BY gmv DESC, stat_date LIMIT 1"]),
    q("s3-047", "各年龄段（00后、90后、80后、80前，出生年份未知的单独算）分别有多少用户？",
      "SELECT CASE WHEN birth_year IS NULL THEN '未知' WHEN birth_year >= 2000 THEN '00后' WHEN birth_year >= 1990 THEN '90后' "
      "WHEN birth_year >= 1980 THEN '80后' ELSE '80前' END AS age_group, COUNT(*) FROM user_info GROUP BY age_group",
      ["user_info"], "L2", ["ambiguous_table", "value_match"],
      alts=["SELECT age_group, COUNT(*) FROM dim_user GROUP BY age_group"]),

    # ---------- 显式表名 ----------
    q("s3-048", "item_brand 表里每个品牌等级各有多少个品牌？",
      "SELECT brand_level, COUNT(*) FROM item_brand GROUP BY brand_level", ["item_brand"], "L1", ["explicit_name"]),
    q("s3-049", "mkt_coupon_receive 中 use_status 为 unused 的记录有多少条？",
      "SELECT COUNT(*) FROM mkt_coupon_receive WHERE use_status = 'unused'",
      ["mkt_coupon_receive"], "L1", ["explicit_name", "value_match"]),
    q("s3-050", "log_visit 里 stay_seconds 超过 300 的访问有多少次？",
      "SELECT COUNT(*) FROM log_visit WHERE stay_seconds > 300", ["log_visit"], "L1", ["explicit_name"]),
]


def main():
    ids = [r["id"] for r in QUESTIONS]
    assert len(ids) == len(set(ids)), "duplicate ids"
    with open(HERE / "s3.jsonl", "w", encoding="utf-8", newline="\n") as f:
        for r in QUESTIONS:
            f.write(json.dumps(r, ensure_ascii=False) + "\n")
    tags, diff = {}, {}
    for r in QUESTIONS:
        for t in r["tags"]:
            tags[t] = tags.get(t, 0) + 1
        diff[r["difficulty"]] = diff.get(r["difficulty"], 0) + 1
    print(f"{len(QUESTIONS)} questions; tags {dict(sorted(tags.items()))}; difficulty {dict(sorted(diff.items()))}")


if __name__ == "__main__":
    main()
