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

import com.alibaba.cloud.ai.dataagent.entity.SchemaAnnotation;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 补充注释的读写（schema annotation spec 5.1）。时间由调用方传入，MySQL 和 H2 行为一致。
 */
@Mapper
public interface SchemaAnnotationMapper {

	@Select("SELECT * FROM schema_annotation WHERE datasource_id = #{datasourceId}")
	List<SchemaAnnotation> selectByDatasource(@Param("datasourceId") Integer datasourceId);

	@Select("SELECT * FROM schema_annotation WHERE datasource_id = #{datasourceId} AND table_name = #{tableName}")
	List<SchemaAnnotation> selectByTable(@Param("datasourceId") Integer datasourceId,
			@Param("tableName") String tableName);

	@Select("SELECT * FROM schema_annotation WHERE id = #{id}")
	SchemaAnnotation selectById(@Param("id") Long id);

	@Select("""
			SELECT * FROM schema_annotation
			WHERE datasource_id = #{datasourceId} AND scope = #{scope} AND table_name = #{tableName}
			  AND column_name = #{columnName}
			""")
	SchemaAnnotation selectOne(@Param("datasourceId") Integer datasourceId, @Param("scope") String scope,
			@Param("tableName") String tableName, @Param("columnName") String columnName);

	@Insert("""
			INSERT INTO schema_annotation (datasource_id, scope, table_name, column_name, source, description, synonyms,
			    role, grain, confidence, evidence, status, original_comment, structure_hash, model, job_id,
			    create_time, update_time)
			VALUES (#{datasourceId}, #{scope}, #{tableName}, #{columnName}, #{source}, #{description}, #{synonyms},
			    #{role}, #{grain}, #{confidence}, #{evidence}, #{status}, #{originalComment}, #{structureHash},
			    #{model}, #{jobId}, #{createTime}, #{updateTime})
			""")
	@Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
	int insert(SchemaAnnotation annotation);

	/** 覆盖生成的内容（重新生成、跨表统一时用）。人工编辑过的行由调用方跳过。 */
	@Update("""
			UPDATE schema_annotation SET source = #{source}, description = #{description}, synonyms = #{synonyms},
			    role = #{role}, grain = #{grain}, confidence = #{confidence}, evidence = #{evidence}, status = #{status},
			    original_comment = #{originalComment}, structure_hash = #{structureHash}, model = #{model},
			    job_id = #{jobId}, update_time = #{updateTime}
			WHERE id = #{id}
			""")
	int updateContent(SchemaAnnotation annotation);

	@Update("UPDATE schema_annotation SET status = #{status}, update_time = #{now} WHERE id = #{id}")
	int updateStatus(@Param("id") Long id, @Param("status") String status, @Param("now") LocalDateTime now);

	/** 记下当前结构的哈希（人工修改过期的注释后，下次同步时调用） */
	@Update("UPDATE schema_annotation SET structure_hash = #{hash} WHERE id = #{id}")
	int updateStructureHash(@Param("id") Long id, @Param("hash") String hash);

	@Update("""
			<script>
			UPDATE schema_annotation SET status = #{status}, update_time = #{now}
			WHERE id IN <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>
			</script>
			""")
	int updateStatusByIds(@Param("ids") List<Long> ids, @Param("status") String status,
			@Param("now") LocalDateTime now);

}
