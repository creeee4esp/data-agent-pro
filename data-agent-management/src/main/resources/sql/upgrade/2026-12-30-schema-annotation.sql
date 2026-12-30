-- 用大模型补充表和列的注释（docs/specs/2026-12-30-schema-annotation-spec.md 第 5 节）的升级脚本，用于已有的 MySQL 库。
-- 前置：已执行 2026-12-30-schema-doc-snapshot.sql。全新安装不需要执行：schema.sql 里已经有这些表。
-- 只执行一次。

CREATE TABLE IF NOT EXISTS schema_annotation (
  id BIGINT NOT NULL AUTO_INCREMENT,
  datasource_id INT NOT NULL COMMENT '数据源ID',
  scope VARCHAR(16) NOT NULL COMMENT 'DATABASE 整个库 / TABLE / COLUMN',
  table_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL DEFAULT '' COMMENT '表名，整个库为空',
  column_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL DEFAULT '' COMMENT '列名，表和整个库为空',
  source VARCHAR(16) NOT NULL COMMENT 'LLM 模型生成 / MANUAL 人工编辑',
  description TEXT NOT NULL COMMENT '描述；整个库时是库级推断的 JSON',
  synonyms VARCHAR(500) DEFAULT NULL COMMENT '同义词，逗号分隔',
  role VARCHAR(16) DEFAULT NULL COMMENT '列的用途',
  grain VARCHAR(255) DEFAULT NULL COMMENT '表的粒度（一行代表什么）',
  confidence VARCHAR(8) DEFAULT NULL COMMENT 'HIGH / MEDIUM / LOW；人工编辑为空',
  evidence TEXT DEFAULT NULL COMMENT '依据，JSON 数组',
  status VARCHAR(16) NOT NULL COMMENT 'PENDING 待审核 / ACCEPTED 已采用 / REJECTED 已拒绝 / STALE 已过期',
  original_comment VARCHAR(1000) DEFAULT NULL COMMENT '生成时数据库里的原注释',
  structure_hash CHAR(64) NOT NULL COMMENT '生成时结构的 SHA-256，用于判断是否过期',
  model VARCHAR(512) DEFAULT NULL COMMENT '生成用的模型',
  job_id BIGINT DEFAULT NULL COMMENT '生成任务ID',
  create_time DATETIME(3) NOT NULL COMMENT '创建时间',
  update_time DATETIME(3) NOT NULL COMMENT '更新时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_schema_annotation (datasource_id, scope, table_name, column_name),
  INDEX idx_schema_annotation_status (datasource_id, status),
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '表和列的补充注释';

CREATE TABLE IF NOT EXISTS schema_annotation_job (
  id BIGINT NOT NULL AUTO_INCREMENT,
  datasource_id INT NOT NULL COMMENT '数据源ID',
  scope VARCHAR(16) NOT NULL COMMENT 'MISSING 只补缺注释的列 / ALL 全部 / TABLES 指定的表',
  tables TEXT DEFAULT NULL COMMENT '指定的表名（JSON 数组）',
  hide_comments TINYINT NOT NULL DEFAULT 0 COMMENT '评估模式：生成时隐藏原注释',
  auto_accept_high TINYINT NOT NULL DEFAULT 0 COMMENT '高置信度的注释自动采用',
  model VARCHAR(512) DEFAULT NULL COMMENT '使用的模型',
  status VARCHAR(16) NOT NULL COMMENT 'PENDING / RUNNING / SUCCEEDED / FAILED',
  phase VARCHAR(16) DEFAULT NULL COMMENT 'PROFILING / INFERRING / GENERATING / UNIFYING',
  table_total INT NOT NULL DEFAULT 0 COMMENT '要处理的表数',
  table_done INT NOT NULL DEFAULT 0 COMMENT '已处理的表数',
  tables_failed INT NOT NULL DEFAULT 0 COMMENT '生成失败的表数',
  annotations_written INT NOT NULL DEFAULT 0 COMMENT '写入的注释数',
  error_msg VARCHAR(1000) DEFAULT NULL COMMENT '失败原因',
  error_detail TEXT DEFAULT NULL COMMENT '失败的表和原因（JSON）',
  active_key INT DEFAULT NULL COMMENT '任务未结束时等于 datasource_id，结束后置空',
  create_time DATETIME(3) NOT NULL COMMENT '提交时间',
  start_time DATETIME(3) DEFAULT NULL COMMENT '开始执行时间',
  heartbeat_time DATETIME(3) NOT NULL COMMENT '最近一次心跳',
  finish_time DATETIME(3) DEFAULT NULL COMMENT '结束时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_schema_annotation_job_active (active_key),
  INDEX idx_schema_annotation_job_datasource (datasource_id, id),
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '注释生成任务';
