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
package com.alibaba.cloud.ai.dataagent.mapper;

import com.alibaba.cloud.ai.dataagent.entity.SchemaInitJob;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/**
 * 数据源初始化任务的读写（schema init job spec 3、4.3）。时间都由调用方传入，MySQL 和 H2 行为一致。
 * <p>
 * SQL 里直接写了 PENDING、RUNNING、SUCCEEDED、FAILED，改名要一起改。
 */
@Mapper
public interface SchemaInitJobMapper {

	/** 插入一个 PENDING 任务。这个数据源已有未结束的任务时撞上 active_key 唯一索引，抛 DuplicateKeyException。 */
	@Insert("""
			INSERT INTO schema_init_job (datasource_id, agent_id, trigger_type, mode, status, table_total, table_done,
			    doc_total, doc_done, active_key, create_time, heartbeat_time)
			VALUES (#{datasourceId}, #{agentId}, #{triggerType}, #{mode}, 'PENDING', 0, 0, 0, 0, #{datasourceId},
			    #{createTime}, #{createTime})
			""")
	@Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
	int insert(SchemaInitJob job);

	@Select("SELECT * FROM schema_init_job WHERE id = #{id}")
	SchemaInitJob selectById(@Param("id") Long id);

	/** 这个数据源未结束的任务；没有时为 null。 */
	@Select("SELECT * FROM schema_init_job WHERE active_key = #{datasourceId}")
	SchemaInitJob selectActive(@Param("datasourceId") Integer datasourceId);

	/** 这个数据源最近一次的任务；没有时为 null。 */
	@Select("SELECT * FROM schema_init_job WHERE datasource_id = #{datasourceId} ORDER BY id DESC LIMIT 1")
	SchemaInitJob selectLatest(@Param("datasourceId") Integer datasourceId);

	/** 开始执行。只改 PENDING 的：改不到说明任务已被判定中断。 */
	@Update("""
			UPDATE schema_init_job SET status = 'RUNNING', phase = 'READING', start_time = #{now}, heartbeat_time = #{now}
			WHERE id = #{id} AND status = 'PENDING'
			""")
	int markRunning(@Param("id") Long id, @Param("now") LocalDateTime now);

	/** 写进度和心跳。只改 RUNNING 的。 */
	@Update("""
			UPDATE schema_init_job SET phase = #{phase}, table_total = #{tableTotal}, table_done = #{tableDone},
			    doc_total = #{docTotal}, doc_done = #{docDone}, heartbeat_time = #{now}
			WHERE id = #{id} AND status = 'RUNNING'
			""")
	int updateProgress(@Param("id") Long id, @Param("phase") String phase, @Param("tableTotal") int tableTotal,
			@Param("tableDone") int tableDone, @Param("docTotal") int docTotal, @Param("docDone") int docDone,
			@Param("now") LocalDateTime now);

	/** 进入终态并释放 active_key。只改还没结束的：已被判定中断的任务不会被改回成功。 */
	@Update("""
			UPDATE schema_init_job SET status = #{status}, error_msg = #{errorMsg}, active_key = NULL,
			    finish_time = #{now}, heartbeat_time = #{now}
			WHERE id = #{id} AND active_key IS NOT NULL
			""")
	int finish(@Param("id") Long id, @Param("status") String status, @Param("errorMsg") String errorMsg,
			@Param("now") LocalDateTime now);

	/** 写入同步结果的文档数。 */
	@Update("""
			UPDATE schema_init_job SET docs_added = #{added}, docs_reembedded = #{reembedded},
			    docs_meta_updated = #{metaUpdated}, docs_deleted = #{deleted}
			WHERE id = #{id}
			""")
	int updateResult(@Param("id") Long id, @Param("added") int added, @Param("reembedded") int reembedded,
			@Param("metaUpdated") int metaUpdated, @Param("deleted") int deleted);

	/** 把心跳早于 {@code before} 的未结束任务标记为失败。 */
	@Update("""
			UPDATE schema_init_job SET status = 'FAILED', error_msg = #{errorMsg}, active_key = NULL, finish_time = #{now}
			WHERE active_key IS NOT NULL AND heartbeat_time < #{before}
			""")
	int failStale(@Param("before") LocalDateTime before, @Param("errorMsg") String errorMsg,
			@Param("now") LocalDateTime now);

}
