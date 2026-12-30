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

import com.alibaba.cloud.ai.dataagent.entity.ChatTurn;
import com.alibaba.cloud.ai.dataagent.entity.ChatTurnIndexRow;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 问答轮次的读写。状态变更都是条件更新：条件不满足时影响 0 行，调用方据此知道状态已经变了。
 */
@Mapper
public interface ChatTurnMapper {

	/** 锁住会话行，同一会话创建轮次时串行（spec 规则 1）。 */
	@Select("SELECT id FROM chat_session WHERE id = #{sessionId} FOR UPDATE")
	String lockSession(@Param("sessionId") String sessionId);

	@Select("SELECT COALESCE(MAX(turn_no), 0) FROM chat_turn WHERE session_id = #{sessionId}")
	int maxTurnNo(@Param("sessionId") String sessionId);

	@Select("SELECT * FROM chat_turn WHERE id = #{id}")
	ChatTurn selectById(@Param("id") String id);

	/** 会话里轮次号最大的那一轮，不论状态（评分资格按它判断，rating spec 4.2）。 */
	@Select("SELECT * FROM chat_turn WHERE session_id = #{sessionId} ORDER BY turn_no DESC LIMIT 1")
	ChatTurn selectLatestBySession(@Param("sessionId") String sessionId);

	@Select("""
			SELECT * FROM chat_turn
			WHERE session_id = #{sessionId} AND status IN ('RUNNING', 'PAUSED', 'WAITING_REVIEW')
			ORDER BY turn_no DESC LIMIT 1
			""")
	ChatTurn selectOpenBySession(@Param("sessionId") String sessionId);

	@Insert("""
			INSERT INTO chat_turn (id, session_id, turn_no, question, status, thread_id, datasource_id, create_time)
			VALUES (#{id}, #{sessionId}, #{turnNo}, #{question}, #{status}, #{threadId}, #{datasourceId}, #{createTime})
			""")
	int insert(ChatTurn turn);

	/** 插入一个已经结束的轮次（迁移旧聊天记忆用），带状态和结束时间。 */
	@Insert("""
			INSERT INTO chat_turn (id, session_id, turn_no, question, status, create_time, finish_time)
			VALUES (#{id}, #{sessionId}, #{turnNo}, #{question}, #{status}, #{createTime}, #{finishTime})
			""")
	int insertFinished(ChatTurn turn);

	/** 会话里轮次号大于 afterTurnNo 的已完成轮次，按轮次号排序（多轮历史、摘要用）。 */
	@Select("""
			SELECT * FROM chat_turn
			WHERE session_id = #{sessionId} AND status = 'COMPLETED' AND turn_no > #{afterTurnNo}
			ORDER BY turn_no
			""")
	List<ChatTurn> selectCompletedAfter(@Param("sessionId") String sessionId, @Param("afterTurnNo") int afterTurnNo);

	@Select("""
			SELECT COUNT(*) FROM chat_turn
			WHERE session_id = #{sessionId} AND status = 'COMPLETED' AND turn_no > #{afterTurnNo}
			""")
	int countCompletedAfter(@Param("sessionId") String sessionId, @Param("afterTurnNo") int afterTurnNo);

	/**
	 * 会话里所有已完成轮次的索引（spec 6.2）：轮次号、完成时间，以及有没有 SCHEMA 和 SQL 产物，按轮次号排序。
	 */
	@Select("""
			SELECT t.id, t.turn_no, t.finish_time,
			  (SELECT COUNT(*) FROM chat_turn_artifact a WHERE a.turn_id = t.id AND a.kind = 'SCHEMA') AS schema_count,
			  (SELECT COUNT(*) FROM chat_turn_artifact a WHERE a.turn_id = t.id AND a.kind = 'SQL') AS sql_count
			FROM chat_turn t
			WHERE t.session_id = #{sessionId} AND t.status = 'COMPLETED'
			ORDER BY t.turn_no
			""")
	List<ChatTurnIndexRow> selectCompletedIndex(@Param("sessionId") String sessionId);

	/** 记录追问路线：依据的轮次和类型（spec 4.2，这两项只存在这里）。 */
	@Update("UPDATE chat_turn SET parent_turn_id = #{parentTurnId}, follow_up_type = #{followUpType} WHERE id = #{id}")
	int updateFollowUp(@Param("id") String id, @Param("parentTurnId") String parentTurnId,
			@Param("followUpType") String followUpType);

	/** 未结束状态之间的切换：只有 thread_id 和当前状态都对得上才改；回退分叉时同时换成新的 thread_id。 */
	@Update("""
			UPDATE chat_turn SET status = #{to}, thread_id = #{newThreadId}
			WHERE thread_id = #{threadId} AND status = #{from}
			""")
	int transition(@Param("threadId") String threadId, @Param("from") String from, @Param("to") String to,
			@Param("newThreadId") String newThreadId);

	@Update("""
			UPDATE chat_turn SET status = 'COMPLETED', trace_id = #{traceId}, finish_time = #{now}
			WHERE thread_id = #{threadId} AND status = 'RUNNING'
			""")
	int complete(@Param("threadId") String threadId, @Param("traceId") String traceId, @Param("now") LocalDateTime now);

	/** 结束一个还没结束的轮次：失败、取消、过期。 */
	@Update("""
			UPDATE chat_turn SET status = #{to}, finish_time = #{now}
			WHERE thread_id = #{threadId} AND status IN ('RUNNING', 'PAUSED', 'WAITING_REVIEW')
			""")
	int finishOpenByThread(@Param("threadId") String threadId, @Param("to") String to, @Param("now") LocalDateTime now);

	/** 新问题到来：同一会话里还没结束的轮次一律取消（spec 规则 1、D8）。 */
	@Update("""
			UPDATE chat_turn SET status = 'CANCELLED', finish_time = #{now}
			WHERE session_id = #{sessionId} AND status IN ('RUNNING', 'PAUSED', 'WAITING_REVIEW')
			""")
	int cancelOpenBySession(@Param("sessionId") String sessionId, @Param("now") LocalDateTime now);

	/** 服务启动：运行中、暂停中的轮次已无法恢复。等审批的不动，它的 checkpoint 还在。 */
	@Update("""
			UPDATE chat_turn SET status = 'EXPIRED', finish_time = #{now}
			WHERE status IN ('RUNNING', 'PAUSED')
			""")
	int expireInterrupted(@Param("now") LocalDateTime now);

}
