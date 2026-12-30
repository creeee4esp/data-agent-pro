-- 业务知识绑定数据源（docs/specs/2026-12-29-knowledge-scope-filter-spec.md 第 4 节）的升级脚本。
-- 前置：已有 MySQL 库。全新安装不需要执行：schema.sql 里已有这些列。
-- 只执行一次。
-- 注意：旧数据的 datasource_id 故意保留为 NULL，由 tools/seed/bind_business_knowledge.py 统一绑定到电商智能体，
-- 同时修改 MySQL 和向量库 metadata。

ALTER TABLE business_knowledge
  ADD COLUMN datasource_id INT DEFAULT NULL COMMENT '所属数据源ID；历史未绑定行为 NULL' AFTER agent_id,
  ADD INDEX idx_business_knowledge_agent_ds (agent_id, datasource_id),
  ADD INDEX idx_business_knowledge_datasource (datasource_id),
  ADD CONSTRAINT fk_business_knowledge_datasource
    FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE;
