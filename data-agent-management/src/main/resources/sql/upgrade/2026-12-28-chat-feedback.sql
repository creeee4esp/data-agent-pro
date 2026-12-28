-- 回答评分（docs/specs/2026-12-21-answer-rating-spec.md 第 3 节）的升级脚本，用于已有的 MySQL 库。
-- 前置：已执行 2026-12-28-chat-turn.sql。全新安装不需要执行：schema.sql 里已经有这张表。
-- 只执行一次。

CREATE TABLE IF NOT EXISTS chat_feedback (
  id BIGINT NOT NULL AUTO_INCREMENT,
  turn_id VARCHAR(36) NOT NULL COMMENT '轮次ID',
  trace_id VARCHAR(32) DEFAULT NULL COMMENT '这一轮最终那段执行的 Langfuse trace，从 chat_turn.trace_id 复制；Langfuse 关闭时为空',
  score TINYINT NOT NULL COMMENT '1～5 星',
  version INT NOT NULL DEFAULT 1 COMMENT '每次改分加 1，用于判断同步的是不是最新的分',
  langfuse_synced TINYINT NOT NULL DEFAULT 0 COMMENT '当前版本是否已写入 Langfuse：0 否，1 是',
  create_time DATETIME(3) NOT NULL COMMENT '首次打分时间',
  update_time DATETIME(3) NOT NULL COMMENT '最后改分时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_chat_feedback_turn (turn_id),
  INDEX idx_chat_feedback_score (score),
  INDEX idx_chat_feedback_update_time (update_time),
  FOREIGN KEY (turn_id) REFERENCES chat_turn(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '用户对一轮回答的评分';
