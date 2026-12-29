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
package com.alibaba.cloud.ai.dataagent.service.schema;

/**
 * 数据源初始化的进度回调（schema init job spec 4.3）。读表是多线程并行的，实现必须线程安全。
 */
public interface SchemaInitProgress {

	/** 不汇报进度 */
	SchemaInitProgress NONE = new SchemaInitProgress() {
	};

	/** 读到表清单，开始读取每张表的列和样本值。 */
	default void reading(int tableTotal) {
	}

	/** 读完一张表的列和样本值。 */
	default void tableRead() {
	}

	/** 开始写入向量。 */
	default void writing(int docTotal) {
	}

	/** 又写完了 {@code count} 个文档。 */
	default void docsWritten(int count) {
	}

}
