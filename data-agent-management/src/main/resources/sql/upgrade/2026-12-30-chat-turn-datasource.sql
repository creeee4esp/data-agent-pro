-- 轮次记下使用的数据源（docs/specs/2026-12-30-turn-context-and-stop-explain-spec.md 第 11 节）的升级脚本，用于已有的 MySQL 库。
-- 全新安装不需要执行：schema.sql 里已经有这一列。只执行一次。
-- 旧轮次的 datasource_id 保留为 NULL，不往回补：智能体可能换过启用的数据源，补出来的不一定对。

ALTER TABLE chat_turn
  ADD COLUMN datasource_id INT DEFAULT NULL COMMENT '这一轮开始时智能体启用的数据源（逻辑关联，不加外键：删数据源不删历史）' AFTER follow_up_type,
  ADD INDEX idx_chat_turn_datasource (datasource_id, status, finish_time);
