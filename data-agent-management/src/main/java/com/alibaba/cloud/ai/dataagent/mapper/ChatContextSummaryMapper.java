/*
 * Copyright 2024-2026 the original author or authors.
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

import java.time.LocalDateTime;

import com.alibaba.cloud.ai.dataagent.entity.ChatContextSummary;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 多轮上下文摘要表的读写。时间都由调用方传入，不用数据库的 NOW()，MySQL 和 H2 行为一致。
 */
@Mapper
public interface ChatContextSummaryMapper {

	@Select("SELECT * FROM chat_context_summary WHERE conversation_id = #{conversationId}")
	ChatContextSummary selectByConversationId(@Param("conversationId") String conversationId);

	/** 插入一行空摘要（覆盖 0 轮）；行已存在时数据库报主键冲突，由调用方忽略。 */
	@Insert("INSERT INTO chat_context_summary (conversation_id, covered_until_turn_no, version, update_time) "
			+ "VALUES (#{conversationId}, 0, 0, #{now})")
	int insertEmpty(@Param("conversationId") String conversationId, @Param("now") LocalDateTime now);

	/** 抢租约：没有租约或租约已过期时才能抢到。返回 1 表示抢到。 */
	@Update("UPDATE chat_context_summary SET lease_token = #{token}, lease_until = #{until} "
			+ "WHERE conversation_id = #{conversationId} AND (lease_until IS NULL OR lease_until < #{now})")
	int claimLease(@Param("conversationId") String conversationId, @Param("token") String token,
			@Param("until") LocalDateTime until, @Param("now") LocalDateTime now);

	/**
	 * 写入新摘要并释放租约。版本号和租约都要对得上：版本号变了说明已有别的任务写过（幂等），租约变了说明自己的租约已过期被接管。
	 */
	@Update("UPDATE chat_context_summary SET summary = #{summary}, covered_until_turn_no = #{coveredUntilTurnNo}, "
			+ "version = version + 1, lease_token = NULL, lease_until = NULL, update_time = #{now} "
			+ "WHERE conversation_id = #{conversationId} AND version = #{version} AND lease_token = #{token}")
	int updateSummary(@Param("conversationId") String conversationId, @Param("summary") String summary,
			@Param("coveredUntilTurnNo") int coveredUntilTurnNo, @Param("version") int version,
			@Param("token") String token, @Param("now") LocalDateTime now);

	/** 释放自己的租约（只释放 token 相同的）。 */
	@Update("UPDATE chat_context_summary SET lease_token = NULL, lease_until = NULL "
			+ "WHERE conversation_id = #{conversationId} AND lease_token = #{token}")
	int releaseLease(@Param("conversationId") String conversationId, @Param("token") String token);

	@Delete("DELETE FROM chat_context_summary WHERE conversation_id = #{conversationId}")
	int deleteByConversationId(@Param("conversationId") String conversationId);

}
