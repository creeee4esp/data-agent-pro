-- 数据源向量增量同步（docs/specs/2026-12-30-schema-incremental-sync-spec.md 第 4 节）的升级脚本，用于已有的 MySQL 库。
-- 前置：已执行 2026-12-29-schema-init-job.sql。全新安装不需要执行：schema.sql 里已经有这些表和列。
-- 只执行一次。

ALTER TABLE schema_init_job
  ADD COLUMN mode VARCHAR(16) NOT NULL DEFAULT 'FULL' COMMENT 'INCREMENTAL 增量同步，FULL 全量重建' AFTER trigger_type,
  ADD COLUMN docs_added INT NOT NULL DEFAULT 0 COMMENT '新增的文档数' AFTER doc_done,
  ADD COLUMN docs_reembedded INT NOT NULL DEFAULT 0 COMMENT '文本变了、重新生成向量的文档数' AFTER docs_added,
  ADD COLUMN docs_meta_updated INT NOT NULL DEFAULT 0 COMMENT '只改 metadata 的文档数' AFTER docs_reembedded,
  ADD COLUMN docs_deleted INT NOT NULL DEFAULT 0 COMMENT '删除的文档数' AFTER docs_meta_updated,
  MODIFY COLUMN trigger_type VARCHAR(16) NOT NULL COMMENT '触发方式：MANUAL 页面点击，STARTUP 启动时自动初始化，TABLES_SAVED 保存选表后';

CREATE TABLE IF NOT EXISTS schema_doc_snapshot (
  id BIGINT NOT NULL AUTO_INCREMENT,
  datasource_id INT NOT NULL COMMENT '数据源ID',
  doc_type VARCHAR(16) NOT NULL COMMENT 'TABLE / COLUMN',
  table_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '表名',
  column_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL DEFAULT '' COMMENT '列名，表文档为空字符串',
  doc_id VARCHAR(64) NOT NULL COMMENT '向量库里的文档ID',
  text_hash CHAR(64) NOT NULL COMMENT '存储文本的 SHA-256',
  meta_hash CHAR(64) NOT NULL COMMENT '结构 metadata 的 SHA-256',
  embedding_model VARCHAR(512) NOT NULL COMMENT '生成向量的 Embedding 模型',
  update_time DATETIME(3) NOT NULL COMMENT '最后写入时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_schema_doc_snapshot (datasource_id, doc_type, table_name, column_name),
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '数据源向量文档的结构快照';
