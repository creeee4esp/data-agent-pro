-- 问答轮次（docs/specs/2026-12-28-chat-turn-follow-up-spec.md 第 4 节）的升级脚本，用于已有的 MySQL 库。
-- 全新安装不需要执行：schema.sql 已包含同样的表和列。
-- 只执行一次：最后两条 ALTER 重复执行会报"列已存在"/"索引已存在"。

CREATE TABLE IF NOT EXISTS chat_turn (
  id VARCHAR(36) NOT NULL COMMENT '轮次ID(UUID)',
  session_id VARCHAR(36) NOT NULL COMMENT '会话ID',
  turn_no INT NOT NULL COMMENT '会话内轮次号，从 1 开始',
  question TEXT NOT NULL COMMENT '用户原话',
  status VARCHAR(16) NOT NULL COMMENT 'RUNNING/PAUSED/WAITING_REVIEW/COMPLETED/FAILED/CANCELLED/EXPIRED',
  thread_id VARCHAR(36) DEFAULT NULL COMMENT '当前的图执行ID，回退分叉后更新',
  trace_id VARCHAR(32) DEFAULT NULL COMMENT '最终那段 Langfuse trace',
  parent_turn_id VARCHAR(36) DEFAULT NULL COMMENT '追问依赖的轮次',
  follow_up_type VARCHAR(16) DEFAULT NULL COMMENT 'NEW/REFINE/EXTEND/ABOUT_RESULT',
  create_time DATETIME(3) NOT NULL COMMENT '创建时间',
  finish_time DATETIME(3) DEFAULT NULL COMMENT '进入终态的时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_chat_turn_session_no (session_id, turn_no),
  INDEX idx_chat_turn_thread (thread_id),
  INDEX idx_chat_turn_status (status),
  FOREIGN KEY (session_id) REFERENCES chat_session(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '问答轮次';

CREATE TABLE IF NOT EXISTS chat_turn_artifact (
  id BIGINT NOT NULL AUTO_INCREMENT,
  turn_id VARCHAR(36) NOT NULL COMMENT '轮次ID',
  kind VARCHAR(32) NOT NULL COMMENT '产物类型',
  step_no INT NOT NULL DEFAULT 0 COMMENT '计划步骤号，0 表示整轮级别',
  payload_version INT NOT NULL DEFAULT 1 COMMENT 'payload 结构版本',
  payload JSON NOT NULL COMMENT '产物内容',
  update_time DATETIME(3) NOT NULL COMMENT '最后写入时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_chat_turn_artifact (turn_id, kind, step_no),
  INDEX idx_chat_turn_artifact_kind_time (kind, update_time),
  FOREIGN KEY (turn_id) REFERENCES chat_turn(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '轮次产物';

ALTER TABLE chat_message ADD COLUMN turn_id VARCHAR(36) DEFAULT NULL COMMENT '轮次ID' AFTER session_id;
ALTER TABLE chat_message ADD INDEX idx_turn_id (turn_id);
