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

import com.alibaba.cloud.ai.dataagent.entity.ChatFeedback;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 回答评分的读写。覆盖写和产物表一样只用标准 SQL：先 update，没有再 insert，insert 撞上唯一约束时再 update 一次。
 */
@Mapper
public interface ChatFeedbackMapper {

	@Select("SELECT * FROM chat_feedback WHERE turn_id = #{turnId}")
	ChatFeedback selectByTurn(@Param("turnId") String turnId);

	/** 改分：version 加 1，同步标记重置。 */
	@Update("""
			UPDATE chat_feedback
			SET score = #{score}, trace_id = #{traceId}, version = version + 1, langfuse_synced = 0,
			    update_time = #{updateTime}
			WHERE turn_id = #{turnId}
			""")
	int update(ChatFeedback feedback);

	@Insert("""
			INSERT INTO chat_feedback (turn_id, trace_id, score, version, langfuse_synced, create_time, update_time)
			VALUES (#{turnId}, #{traceId}, #{score}, 1, 0, #{updateTime}, #{updateTime})
			""")
	int insert(ChatFeedback feedback);

	/** 同步成功：只有版本没变（期间没有再改分）时才标记。 */
	@Update("UPDATE chat_feedback SET langfuse_synced = 1 WHERE turn_id = #{turnId} AND version = #{version}")
	int markSynced(@Param("turnId") String turnId, @Param("version") int version);

}
