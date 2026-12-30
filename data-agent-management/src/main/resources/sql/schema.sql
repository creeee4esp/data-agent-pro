-- 简化的数据库初始化脚本，兼容Spring Boot SQL初始化

-- 智能体表
CREATE TABLE IF NOT EXISTS agent (
    id INT NOT NULL AUTO_INCREMENT,
    name VARCHAR(255) NOT NULL COMMENT '智能体名称',
    description TEXT COMMENT '智能体描述',
    avatar TEXT COMMENT '头像URL',
    status VARCHAR(50) DEFAULT 'draft' COMMENT '状态：draft-待发布，published-已发布，offline-已下线',
    api_key VARCHAR(255) DEFAULT NULL COMMENT '访问 API Key，格式 sk-xxx',
    api_key_enabled TINYINT DEFAULT 0 COMMENT 'API Key 是否启用：0-禁用，1-启用',
    prompt TEXT COMMENT '自定义Prompt配置',
    category VARCHAR(100) COMMENT '分类',
    admin_id BIGINT COMMENT '管理员ID',
    tags TEXT COMMENT '标签，逗号分隔',
    create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (id),
    INDEX idx_name (name),
    INDEX idx_status (status),
    INDEX idx_category (category),
    INDEX idx_admin_id (admin_id)
    ) ENGINE = InnoDB COMMENT = '智能体表';

-- 数据源表（放在业务知识表之前，业务知识的外键引用它）
CREATE TABLE IF NOT EXISTS datasource (
  id INT NOT NULL AUTO_INCREMENT,
  name VARCHAR(255) NOT NULL COMMENT '数据源名称',
  type VARCHAR(50) NOT NULL COMMENT '数据源类型：mysql, postgresql',
  host VARCHAR(255) NOT NULL COMMENT '主机地址',
  port INT NOT NULL COMMENT '端口号',
  database_name VARCHAR(255) NOT NULL COMMENT '数据库名称',
  username VARCHAR(255) NOT NULL COMMENT '用户名',
  password VARCHAR(255) NOT NULL COMMENT '密码（加密存储）',
  connection_url VARCHAR(1000) COMMENT '完整连接URL',
  status VARCHAR(50) DEFAULT 'inactive' COMMENT '状态：active-启用，inactive-禁用',
  test_status VARCHAR(50) DEFAULT 'unknown' COMMENT '连接测试状态：success-成功，failed-失败，unknown-未知',
  description TEXT COMMENT '描述',
  creator_id BIGINT COMMENT '创建者ID',
  create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (id),
  INDEX idx_name (name),
  INDEX idx_type (type),
  INDEX idx_status (status),
  INDEX idx_creator_id (creator_id)
) ENGINE = InnoDB COMMENT = '数据源表';

-- 业务知识表
CREATE TABLE IF NOT EXISTS business_knowledge (
  id INT NOT NULL AUTO_INCREMENT,
  business_term VARCHAR(255) NOT NULL COMMENT '业务名词',
  description TEXT COMMENT '描述',
  synonyms TEXT COMMENT '同义词，逗号分隔',
  is_recall INT DEFAULT 1 COMMENT '是否召回：0-不召回，1-召回',
  agent_id INT NOT NULL COMMENT '关联的智能体ID',
  datasource_id INT DEFAULT NULL COMMENT '所属数据源ID；历史未绑定行为 NULL',
  created_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  embedding_status VARCHAR(20) DEFAULT NULL COMMENT '向量化状态：PENDING待处理，PROCESSING处理中，COMPLETED已完成，FAILED失败',
  error_msg VARCHAR(255) DEFAULT NULL COMMENT '操作失败的错误信息',
  is_deleted INT DEFAULT 0 COMMENT '逻辑删除：0-未删除，1-已删除',
  PRIMARY KEY (id),
  INDEX idx_business_term (business_term),
  INDEX idx_agent_id (agent_id),
  INDEX idx_business_knowledge_agent_ds (agent_id, datasource_id),
  INDEX idx_business_knowledge_datasource (datasource_id),
  INDEX idx_is_recall (is_recall),
  INDEX idx_embedding_status (embedding_status),
  INDEX idx_is_deleted (is_deleted),
  FOREIGN KEY (agent_id) REFERENCES agent(id) ON DELETE CASCADE,
  CONSTRAINT fk_business_knowledge_datasource FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '业务知识表';

-- 语义模型表
CREATE TABLE IF NOT EXISTS `semantic_model` (
  `id` int(11) NOT NULL AUTO_INCREMENT,
  `agent_id` int(11) NOT NULL COMMENT '关联的智能体ID',
  `datasource_id` int(11) NOT NULL COMMENT '关联的数据源ID',
  `table_name` varchar(255) COLLATE utf8mb4_bin NOT NULL COMMENT '关联的表名',
  `column_name` varchar(255) COLLATE utf8mb4_bin NOT NULL DEFAULT '' COMMENT '数据库中的物理字段名 (例如: csat_score)',
  `business_name` varchar(255) COLLATE utf8mb4_bin NOT NULL DEFAULT '' COMMENT '业务名/别名 (例如: 客户满意度分数)',
  `synonyms` text COLLATE utf8mb4_bin COMMENT '业务名的同义词 (例如: 满意度,客户评分)',
  `business_description` text COLLATE utf8mb4_bin COMMENT '业务描述 (用于向LLM解释字段的业务含义)',
  `column_comment` varchar(255) COLLATE utf8mb4_bin DEFAULT NULL COMMENT '数据库中的物理字段的原始注释 ',
  `data_type` varchar(255) COLLATE utf8mb4_bin NOT NULL DEFAULT '' COMMENT '物理数据类型 (例如: int, varchar(20))',
  `status` tinyint(4) NOT NULL DEFAULT '1' COMMENT '0 停用 1 启用',
  `created_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `idx_agent_id` (`agent_id`) USING BTREE,
  KEY `idx_field_name` (`business_name`) USING BTREE,
  KEY `idx_status` (`status`) USING BTREE,
  CONSTRAINT `fk_semantic_model_agent` FOREIGN KEY (`agent_id`) REFERENCES `agent` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB AUTO_INCREMENT=4 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin ROW_FORMAT=DYNAMIC COMMENT='语义模型表';


-- 智能体知识表
CREATE TABLE IF NOT EXISTS `agent_knowledge` (
  `id` int(11) NOT NULL AUTO_INCREMENT COMMENT '主键ID, 用于内部关联',
  `agent_id` int(11) NOT NULL COMMENT '关联的智能体ID',
  `title` varchar(255) COLLATE utf8mb4_bin NOT NULL COMMENT '知识的标题 (用户定义, 用于在UI上展示和识别)',
  `type` varchar(50) COLLATE utf8mb4_bin NOT NULL COMMENT '知识类型: DOCUMENT-文档, QA-问答, FAQ-常见问题',
  `question` text COLLATE utf8mb4_bin COMMENT '问题 (仅当type为QA或FAQ时使用)',
  `content` mediumtext COLLATE utf8mb4_bin COMMENT '知识内容 (对于QA/FAQ是答案; 对于DOCUMENT, 此字段通常为空)',
  `is_recall` int(11) DEFAULT 1 COMMENT '业务状态: 1=召回, 0=非召回',
  `embedding_status` varchar(20) COLLATE utf8mb4_bin DEFAULT NULL COMMENT '向量化状态：PENDING待处理，PROCESSING处理中，COMPLETED已完成，FAILED失败',
  `error_msg` varchar(255) COLLATE utf8mb4_bin DEFAULT NULL COMMENT '操作失败的错误信息',
  `source_filename` varchar(500) COLLATE utf8mb4_bin DEFAULT NULL COMMENT '上传时的原始文件名',
  `file_path` varchar(500) COLLATE utf8mb4_bin DEFAULT NULL COMMENT '文件在服务器上的物理存储路径',
  `file_size` bigint(20) DEFAULT NULL COMMENT '文件大小 (字节)',
  `file_type` varchar(255) COLLATE utf8mb4_bin DEFAULT NULL COMMENT '文件类型（pdf,md,markdown,doc等）',
  `splitter_type` varchar(50) COLLATE utf8mb4_bin DEFAULT 'token' COMMENT '分块策略类型：token, recursive, sentence, semantic',
  `created_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `updated_time` timestamp NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  `is_deleted` int(11) DEFAULT 0 COMMENT '逻辑删除字段，0=未删除, 1=已删除',
  `is_resource_cleaned` int(11) DEFAULT 0 COMMENT '0=物理资源（文件和向量）未清理, 1=物理资源已清理',
  PRIMARY KEY (`id`) USING BTREE,
  KEY `idx_agent_id_status` (`agent_id`,`is_recall`) USING BTREE,
  KEY `idx_embedding_status` (`embedding_status`) USING BTREE,
  KEY `idx_is_deleted` (`is_deleted`) USING BTREE,
  CONSTRAINT `fk_agent_knowledge_agent` FOREIGN KEY (`agent_id`) REFERENCES `agent` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB AUTO_INCREMENT=18 DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin ROW_FORMAT=DYNAMIC COMMENT='智能体知识源管理表 (支持文档、QA、FAQ)';

-- 逻辑外键配置表
CREATE TABLE IF NOT EXISTS logical_relation (
  id INT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
  datasource_id INT NOT NULL COMMENT '关联的数据源ID',
  source_table_name VARCHAR(100) NOT NULL COMMENT '主表名 (例如 t_order)',
  source_column_name VARCHAR(100) NOT NULL COMMENT '主表字段名 (例如 buyer_uid)',
  target_table_name VARCHAR(100) NOT NULL COMMENT '关联表名 (例如 t_user)',
  target_column_name VARCHAR(100) NOT NULL COMMENT '关联表字段名 (例如 id)',
  relation_type VARCHAR(20) DEFAULT NULL COMMENT '关系类型: 1:1, 1:N, N:1 (辅助LLM理解数据基数，可选)',
  description VARCHAR(500) DEFAULT NULL COMMENT '业务描述: 存入Prompt中帮助LLM理解 (例如: 订单表通过buyer_uid关联用户表id)',
  is_deleted TINYINT(1) DEFAULT 0 COMMENT '逻辑删除: 0-未删除, 1-已删除',
  created_time DATETIME DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  updated_time DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (id),
  INDEX idx_datasource_id (datasource_id) COMMENT '加速根据数据源查找关系的查询',
  INDEX idx_source_table (datasource_id, source_table_name) COMMENT '加速根据表名查找关系的查询',
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '逻辑外键配置表';

-- 智能体数据源关联表
CREATE TABLE IF NOT EXISTS agent_datasource (
  id INT NOT NULL AUTO_INCREMENT,
  agent_id INT NOT NULL COMMENT '智能体ID',
  datasource_id INT NOT NULL COMMENT '数据源ID',
  is_active TINYINT DEFAULT 0 COMMENT '是否启用：0-禁用，1-启用',
  create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_datasource (agent_id, datasource_id),
  INDEX idx_agent_id (agent_id),
  INDEX idx_datasource_id (datasource_id),
  INDEX idx_is_active (is_active),
  FOREIGN KEY (agent_id) REFERENCES agent(id) ON DELETE CASCADE,
  FOREIGN KEY (datasource_id) REFERENCES datasource(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '智能体数据源关联表';

-- 智能体预设问题表
CREATE TABLE IF NOT EXISTS agent_preset_question (
  id INT NOT NULL AUTO_INCREMENT,
  agent_id INT NOT NULL COMMENT '智能体ID',
  question TEXT NOT NULL COMMENT '预设问题内容',
  sort_order INT DEFAULT 0 COMMENT '排序顺序',
  is_active TINYINT DEFAULT 0 COMMENT '是否启用：0-禁用，1-启用',
  create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (id),
  INDEX idx_agent_id (agent_id),
  INDEX idx_sort_order (sort_order),
  INDEX idx_is_active (is_active),
  FOREIGN KEY (agent_id) REFERENCES agent(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '智能体预设问题表';

-- 会话表
CREATE TABLE IF NOT EXISTS chat_session (
  id VARCHAR(36) NOT NULL COMMENT '会话ID（UUID）',
  agent_id INT NOT NULL COMMENT '智能体ID',
  title VARCHAR(255) DEFAULT '新对话' COMMENT '会话标题',
  status VARCHAR(50) DEFAULT 'active' COMMENT '状态：active-活跃，archived-归档，deleted-已删除',
  is_pinned TINYINT DEFAULT 0 COMMENT '是否置顶：0-否，1-是',
  user_id BIGINT COMMENT '用户ID',
  create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (id),
  INDEX idx_agent_id (agent_id),
  INDEX idx_user_id (user_id),
  INDEX idx_status (status),
  INDEX idx_is_pinned (is_pinned),
  INDEX idx_create_time (create_time),
  FOREIGN KEY (agent_id) REFERENCES agent(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '聊天会话表';

-- 消息表
CREATE TABLE IF NOT EXISTS chat_message (
  id BIGINT NOT NULL AUTO_INCREMENT,
  session_id VARCHAR(36) NOT NULL COMMENT '会话ID',
  turn_id VARCHAR(36) DEFAULT NULL COMMENT '轮次ID',
  role VARCHAR(20) NOT NULL COMMENT '角色：user-用户，assistant-助手，system-系统',
  content MEDIUMTEXT NOT NULL COMMENT '消息内容',
  message_type VARCHAR(50) DEFAULT 'text' COMMENT '消息类型：text-文本，sql-SQL查询，result-查询结果，error-错误',
  metadata JSON COMMENT '元数据（JSON格式）',
  create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (id),
  INDEX idx_session_id (session_id),
  INDEX idx_role (role),
  INDEX idx_message_type (message_type),
  INDEX idx_create_time (create_time),
  INDEX idx_turn_id (turn_id),
  FOREIGN KEY (session_id) REFERENCES chat_session(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '聊天消息表';


-- 多轮上下文摘要表：每个会话一行，保存滚动摘要和它覆盖到的轮数
CREATE TABLE IF NOT EXISTS chat_context_summary (
  conversation_id VARCHAR(64) NOT NULL COMMENT '会话ID（与多轮记忆的 conversationId 相同）',
  summary MEDIUMTEXT COMMENT '滚动摘要',
  covered_until_turn_no INT NOT NULL DEFAULT 0 COMMENT '摘要覆盖到第几轮（chat_turn.turn_no，含）',
  version INT NOT NULL DEFAULT 0 COMMENT '乐观锁版本号，每次写入摘要加 1',
  lease_token VARCHAR(36) DEFAULT NULL COMMENT '正在执行的摘要任务标识',
  lease_until DATETIME DEFAULT NULL COMMENT '摘要任务租约到期时间',
  update_time DATETIME DEFAULT NULL COMMENT '摘要更新时间',
  PRIMARY KEY (conversation_id)
) ENGINE = InnoDB COMMENT = '多轮上下文摘要表';


-- 用户Prompt配置表
CREATE TABLE IF NOT EXISTS user_prompt_config (
  id VARCHAR(36) NOT NULL COMMENT '配置ID（UUID）',
  name VARCHAR(255) NOT NULL COMMENT '配置名称',
  prompt_type VARCHAR(100) NOT NULL COMMENT 'Prompt类型（如report-generator, planner等）',
  agent_id INT COMMENT '关联的智能体ID，为空表示全局配置',
  system_prompt TEXT NOT NULL COMMENT '用户自定义系统Prompt内容',
  enabled TINYINT DEFAULT 1 COMMENT '是否启用该配置：0-禁用，1-启用',
  description TEXT COMMENT '配置描述',
  priority INT DEFAULT 0 COMMENT '配置优先级，数字越大优先级越高',
  display_order INT DEFAULT 0 COMMENT '配置显示顺序，数字越小越靠前',
  create_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  update_time TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  creator VARCHAR(255) COMMENT '创建者',
  PRIMARY KEY (id),
  INDEX idx_prompt_type (prompt_type),
  INDEX idx_agent_id (agent_id),
  INDEX idx_enabled (enabled),
  INDEX idx_create_time (create_time),
  INDEX idx_prompt_type_enabled_priority (prompt_type, agent_id, enabled, priority DESC),
  INDEX idx_display_order (display_order ASC)
) ENGINE = InnoDB COMMENT = '用户Prompt配置表';

create table if not exists agent_datasource_tables
(
    id                  int auto_increment primary key,
    agent_datasource_id int                                 not null comment '智能体数据源ID',
    table_name          varchar(255)                        not null comment '数据表名',
    create_time         timestamp default CURRENT_TIMESTAMP null comment '创建时间',
    update_time         timestamp default CURRENT_TIMESTAMP null comment '更新时间',
    constraint agent_datasource_tables_agent_datasource_id_table_name_uindex
        unique (agent_datasource_id, table_name),
    constraint agent_datasource_tables_agent_datasource_id_fk
        foreign key (agent_datasource_id) references agent_datasource (id)
            on update cascade on delete cascade
)
    comment '某个智能体某个数据源所选中的数据表';


-- 模型配置表
CREATE TABLE IF NOT EXISTS `model_config` (
                                              `id` int(11) NOT NULL AUTO_INCREMENT,
    `provider` varchar(255) NOT NULL COMMENT '厂商标识 (方便前端展示回显，实际调用主要靠 baseUrl)',
    `base_url` varchar(255) NOT NULL COMMENT '关键配置',
    `api_key` varchar(255) NOT NULL COMMENT 'API密钥',
    `model_name` varchar(255) NOT NULL COMMENT '模型名称',
    `temperature` decimal(10,2) unsigned DEFAULT '0.00' COMMENT '温度参数',
    `is_active` tinyint(1) DEFAULT '0' COMMENT '是否激活',
    `max_tokens` int(11) DEFAULT '8000' COMMENT '输出响应最大令牌数',
    `model_type` varchar(20) NOT NULL DEFAULT 'CHAT' COMMENT '模型类型 (CHAT/EMBEDDING)',
    `completions_path` varchar(255) DEFAULT NULL COMMENT 'Chat模型专用。附加到 Base URL 的路径。例如OpenAi的/v1/chat/completions',
    `embeddings_path` varchar(255) DEFAULT NULL COMMENT '嵌入模型专用。附加到 Base URL 的路径。',
    `created_time` datetime DEFAULT NULL COMMENT '创建时间',
    `updated_time` datetime DEFAULT NULL COMMENT '更新时间',
    `is_deleted` int(11) DEFAULT '0' COMMENT '0=未删除, 1=已删除',
    -- 新增 AI 代理配置字段（默认关闭以确保零侵入性）
    `proxy_enabled` tinyint(1) DEFAULT '0' COMMENT '是否启用代理：0-禁用，1-启用',
    `proxy_host` varchar(255) DEFAULT NULL COMMENT '代理主机地址',
    `proxy_port` int(11) DEFAULT NULL COMMENT '代理端口',
    `proxy_username` varchar(255) DEFAULT NULL COMMENT '代理用户名（可选）',
    `proxy_password` varchar(255) DEFAULT NULL COMMENT '代理密码（可选）',
    PRIMARY KEY (`id`)
    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 问答轮次：一个问题从提出到回答结束；暂停、审批、回退都属于同一轮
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
  datasource_id INT DEFAULT NULL COMMENT '这一轮开始时智能体启用的数据源（逻辑关联，不加外键：删数据源不删历史）',
  create_time DATETIME(3) NOT NULL COMMENT '创建时间',
  finish_time DATETIME(3) DEFAULT NULL COMMENT '进入终态的时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_chat_turn_session_no (session_id, turn_no),
  INDEX idx_chat_turn_thread (thread_id),
  INDEX idx_chat_turn_status (status),
  INDEX idx_chat_turn_datasource (datasource_id, status, finish_time),
  FOREIGN KEY (session_id) REFERENCES chat_session(id) ON DELETE CASCADE
) ENGINE = InnoDB COMMENT = '问答轮次';

-- 轮次产物：每轮最终采用的计划、选表、SQL、结果等，每个（轮次, 类型, 步骤）一份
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

-- 回答评分：每轮最多一条，挂在轮次上；不进多轮上下文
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

-- 数据源初始化任务：每次初始化一行；active_key 唯一，保证一个数据源只有一个未结束的任务
CREATE TABLE IF NOT EXISTS schema_init_job (
  id BIGINT NOT NULL AUTO_INCREMENT,
  datasource_id INT NOT NULL COMMENT '数据源ID',
  agent_id INT DEFAULT NULL COMMENT '发起任务的智能体ID',
  trigger_type VARCHAR(16) NOT NULL COMMENT '触发方式：MANUAL 页面点击，STARTUP 启动时自动初始化，TABLES_SAVED 保存选表后',
  mode VARCHAR(16) NOT NULL DEFAULT 'FULL' COMMENT 'INCREMENTAL 增量同步，FULL 全量重建',
  status VARCHAR(16) NOT NULL COMMENT 'PENDING / RUNNING / SUCCEEDED / FAILED',
  phase VARCHAR(16) DEFAULT NULL COMMENT '当前阶段：READING 读取表结构，WRITING 写入向量',
  table_total INT NOT NULL DEFAULT 0 COMMENT '要读取的表数',
  table_done INT NOT NULL DEFAULT 0 COMMENT '已读取的表数',
  doc_total INT NOT NULL DEFAULT 0 COMMENT '要写入的文档数（表文档 + 列文档）',
  doc_done INT NOT NULL DEFAULT 0 COMMENT '已写入的文档数',
  docs_added INT NOT NULL DEFAULT 0 COMMENT '新增的文档数',
  docs_reembedded INT NOT NULL DEFAULT 0 COMMENT '文本变了、重新生成向量的文档数',
  docs_meta_updated INT NOT NULL DEFAULT 0 COMMENT '只改 metadata 的文档数',
  docs_deleted INT NOT NULL DEFAULT 0 COMMENT '删除的文档数',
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

-- 数据源向量文档的结构快照：每个表、列文档一行，增量同步按它比较（表名、列名区分大小写）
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

-- 表和列的补充注释（大模型生成或人工编辑）和生成任务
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
