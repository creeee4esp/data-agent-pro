/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.dataagent.enums;

/**
 * 数据源初始化任务的状态（schema init job spec 3.2）。未结束：PENDING、RUNNING；其余是终态。
 */
public enum SchemaInitJobStatus {

	PENDING, RUNNING, SUCCEEDED, FAILED;

	/** 当前阶段 */
	public enum Phase {

		/** 读取表结构和样本值 */
		READING,
		/** 写入向量 */
		WRITING

	}

	/** 触发方式 */
	public enum Trigger {

		/** 页面上点击同步或全量重建 */
		MANUAL,
		/** 启动时自动初始化已发布的智能体 */
		STARTUP,
		/** 保存选表后自动同步 */
		TABLES_SAVED,
		/** 审核补充注释后自动同步 */
		ANNOTATION

	}

	/** 同步方式（incremental sync spec 4.2） */
	public enum Mode {

		/** 增量同步：只处理变化的文档 */
		INCREMENTAL,
		/** 全量重建：重新生成全部文档 */
		FULL

	}

}
