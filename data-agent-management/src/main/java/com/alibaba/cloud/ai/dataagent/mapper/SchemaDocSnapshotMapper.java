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

import com.alibaba.cloud.ai.dataagent.entity.SchemaDocSnapshot;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 结构快照的读写（incremental sync spec 4.1、5.4）。只用标准 SQL：更新 = 按 id 删除旧行 + 插入新行，MySQL 和 H2
 * 行为一致。调用方控制事务和批大小。
 */
@Mapper
public interface SchemaDocSnapshotMapper {

	@Select("SELECT * FROM schema_doc_snapshot WHERE datasource_id = #{datasourceId}")
	List<SchemaDocSnapshot> selectByDatasource(@Param("datasourceId") Integer datasourceId);

	@Select("SELECT COUNT(*) FROM schema_doc_snapshot WHERE datasource_id = #{datasourceId}")
	int countByDatasource(@Param("datasourceId") Integer datasourceId);

	@Insert("""
			<script>
			INSERT INTO schema_doc_snapshot (datasource_id, doc_type, table_name, column_name, doc_id, text_hash,
			    meta_hash, embedding_model, update_time)
			VALUES
			<foreach collection='rows' item='r' separator=','>
			(#{r.datasourceId}, #{r.docType}, #{r.tableName}, #{r.columnName}, #{r.docId}, #{r.textHash},
			 #{r.metaHash}, #{r.embeddingModel}, #{r.updateTime})
			</foreach>
			</script>
			""")
	int insertBatch(@Param("rows") List<SchemaDocSnapshot> rows);

	@Delete("""
			<script>
			DELETE FROM schema_doc_snapshot WHERE id IN
			<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>
			</script>
			""")
	int deleteByIds(@Param("ids") List<Long> ids);

	@Delete("DELETE FROM schema_doc_snapshot WHERE datasource_id = #{datasourceId}")
	int deleteByDatasource(@Param("datasourceId") Integer datasourceId);

}
