-- 数据源初始化改为后台任务（docs/specs/2026-12-29-schema-init-job-spec.md 第 3 节）的升级脚本，用于已有的 MySQL 库。
-- 全新安装不需要执行：schema.sql 里已经有这张表。
-- 只执行一次。

CREATE TABLE IF NOT EXISTS schema_init_job (
  id BIGINT NOT NULL AUTO_INCREMENT,
  datasource_id INT NOT NULL COMMENT '数据源ID',
  agent_id INT DEFAULT NULL COMMENT '发起任务的智能体ID',
  trigger_type VARCHAR(16) NOT NULL COMMENT '触发方式：MANUAL 页面点击，STARTUP 启动时自动初始化',
  status VARCHAR(16) NOT NULL COMMENT 'PENDING / RUNNING / SUCCEEDED / FAILED',
  phase VARCHAR(16) DEFAULT NULL COMMENT '当前阶段：READING 读取表结构，WRITING 写入向量',
  table_total INT NOT NULL DEFAULT 0 COMMENT '要读取的表数',
  table_done INT NOT NULL DEFAULT 0 COMMENT '已读取的表数',
  doc_total INT NOT NULL DEFAULT 0 COMMENT '要写入的文档数（表文档 + 列文档）',
  doc_done INT NOT NULL DEFAULT 0 COMMENT '已写入的文档数',
  error_msg VARCHAR(1000) DEFAULT NULL COMMENT '失败原因',
  active_key INT DEFAULT NULL COMMENT '任务未结束时等于 datasource_id，结束后置空',
  create_time DATETIME(3) NOT NULL COMMENT '提交时间',
  start_time DATETIME(3) DEFAULT NULL COMMENT '开始执行时间',
  heartbeat_time DATETIME(3) NOT NULL COMMENT '最近一次心跳',
  finish_time DATETIME(3) DEFAULT NULL COMMENT '结束时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_schema_init_job_active (active_key),
  INDEX idx_schema_init_job_datasource (datasource_id, id),
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '数据源初始化任务';
