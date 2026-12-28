-- 多轮历史改为从问答轮次生成（docs/specs/2026-12-28-chat-turn-follow-up-spec.md 4.5、5.5）的升级脚本，用于已有的 MySQL 库。
-- 前置：已执行 2026-12-28-chat-turn.sql。全新安装不需要执行：schema.sql 已是新列名。
-- 只执行一次。
-- 旧值是"摘要覆盖了几轮"。启动时会把旧聊天记忆按顺序迁成第 1、2、3……轮，所以旧值可以直接当作轮次号沿用。

ALTER TABLE chat_context_summary
  CHANGE covered_turns covered_until_turn_no INT NOT NULL DEFAULT 0 COMMENT '摘要覆盖到第几轮（chat_turn.turn_no，含）';
