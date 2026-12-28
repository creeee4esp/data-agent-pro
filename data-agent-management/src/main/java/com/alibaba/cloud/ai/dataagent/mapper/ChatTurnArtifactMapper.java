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

import com.alibaba.cloud.ai.dataagent.entity.ChatTurnArtifact;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 轮次产物的读写。覆盖写由调用方组合：先 update，影响 0 行再 insert（见 TurnArtifactService），只用标准 SQL。
 */
@Mapper
public interface ChatTurnArtifactMapper {

	@Update("""
			UPDATE chat_turn_artifact
			SET payload = #{payload}, payload_version = #{payloadVersion}, update_time = #{updateTime}
			WHERE turn_id = #{turnId} AND kind = #{kind} AND step_no = #{stepNo}
			""")
	int update(ChatTurnArtifact artifact);

	@Insert("""
			INSERT INTO chat_turn_artifact (turn_id, kind, step_no, payload_version, payload, update_time)
			VALUES (#{turnId}, #{kind}, #{stepNo}, #{payloadVersion}, #{payload}, #{updateTime})
			""")
	@Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
	int insert(ChatTurnArtifact artifact);

	/** 删除这一轮所有的步骤级产物（写入新计划时调用，spec 规则 3）。 */
	@Delete("DELETE FROM chat_turn_artifact WHERE turn_id = #{turnId} AND step_no > 0")
	int deleteSteps(@Param("turnId") String turnId);

	@Select("SELECT * FROM chat_turn_artifact WHERE turn_id = #{turnId} ORDER BY step_no, kind")
	List<ChatTurnArtifact> selectByTurn(@Param("turnId") String turnId);

	/** 多个轮次的产物，按轮次、步骤号、类型排序（生成多轮历史时一次取回）。 */
	@Select("""
			<script>
			SELECT * FROM chat_turn_artifact WHERE turn_id IN
			<foreach collection="turnIds" item="turnId" open="(" separator="," close=")">#{turnId}</foreach>
			ORDER BY turn_id, step_no, kind
			</script>
			""")
	List<ChatTurnArtifact> selectByTurnIds(@Param("turnIds") List<String> turnIds);

}
