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

import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotationJob;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/**
 * 注释生成任务的读写（schema annotation spec 5.2），和 {@link SchemaInitJobMapper} 同样的互斥和心跳写法。
 */
@Mapper
public interface SchemaAnnotationJobMapper {

	/** 插入 PENDING 任务；这个数据源已有未结束的任务时撞上 active_key 唯一索引。 */
	@Insert("""
			INSERT INTO schema_annotation_job (datasource_id, scope, tables, hide_comments, auto_accept_high, model,
			    status, table_total, table_done, tables_failed, annotations_written, active_key, create_time,
			    heartbeat_time)
			VALUES (#{datasourceId}, #{scope}, #{tables}, #{hideComments}, #{autoAcceptHigh}, #{model}, 'PENDING',
			    0, 0, 0, 0, #{datasourceId}, #{createTime}, #{createTime})
			""")
	@Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
	int insert(SchemaAnnotationJob job);

	@Select("SELECT * FROM schema_annotation_job WHERE id = #{id}")
	SchemaAnnotationJob selectById(@Param("id") Long id);

	@Select("SELECT * FROM schema_annotation_job WHERE active_key = #{datasourceId}")
	SchemaAnnotationJob selectActive(@Param("datasourceId") Integer datasourceId);

	@Select("SELECT * FROM schema_annotation_job WHERE datasource_id = #{datasourceId} ORDER BY id DESC LIMIT 1")
	SchemaAnnotationJob selectLatest(@Param("datasourceId") Integer datasourceId);

	@Update("""
			UPDATE schema_annotation_job SET status = 'RUNNING', phase = 'PROFILING', start_time = #{now},
			    heartbeat_time = #{now}
			WHERE id = #{id} AND status = 'PENDING'
			""")
	int markRunning(@Param("id") Long id, @Param("now") LocalDateTime now);

	@Update("""
			UPDATE schema_annotation_job SET phase = #{phase}, table_total = #{tableTotal}, table_done = #{tableDone},
			    tables_failed = #{tablesFailed}, annotations_written = #{written}, heartbeat_time = #{now}
			WHERE id = #{id} AND status = 'RUNNING'
			""")
	int updateProgress(@Param("id") Long id, @Param("phase") String phase, @Param("tableTotal") int tableTotal,
			@Param("tableDone") int tableDone, @Param("tablesFailed") int tablesFailed, @Param("written") int written,
			@Param("now") LocalDateTime now);

	@Update("""
			UPDATE schema_annotation_job SET status = #{status}, error_msg = #{errorMsg}, error_detail = #{errorDetail},
			    active_key = NULL, finish_time = #{now}, heartbeat_time = #{now}
			WHERE id = #{id} AND active_key IS NOT NULL
			""")
	int finish(@Param("id") Long id, @Param("status") String status, @Param("errorMsg") String errorMsg,
			@Param("errorDetail") String errorDetail, @Param("now") LocalDateTime now);

	@Update("""
			UPDATE schema_annotation_job SET status = 'FAILED', error_msg = #{errorMsg}, active_key = NULL,
			    finish_time = #{now}
			WHERE active_key IS NOT NULL AND heartbeat_time < #{before}
			""")
	int failStale(@Param("before") LocalDateTime before, @Param("errorMsg") String errorMsg,
			@Param("now") LocalDateTime now);

}
