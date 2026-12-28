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
package com.alibaba.cloud.ai.dataagent.service.graph.Context;

import lombok.Getter;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;

import java.util.ArrayList;
import java.util.List;

/**
 * 旧聊天记忆里的一轮：用户问题 + AI 计划。只用于把旧记忆迁移成问答轮次（{@link LegacyChatMemoryMigrator}）。
 */
@Getter
public final class ConversationTurn {

	private final String question;

	private final String plan;

	public ConversationTurn(String question, String plan) {
		this.question = question;
		this.plan = plan;
	}

	/**
	 * 把消息配成轮：一条用户消息加上紧随其后的一条 AI 消息算一轮；没有回答的用户消息、多余的 AI 消息都跳过。
	 */
	public static List<ConversationTurn> fromMessages(List<Message> messages) {
		List<ConversationTurn> turns = new ArrayList<>();
		String question = null;
		for (Message message : messages) {
			if (message.getMessageType() == MessageType.USER) {
				question = message.getText();
			}
			else if (message.getMessageType() == MessageType.ASSISTANT && question != null) {
				turns.add(new ConversationTurn(question, message.getText()));
				question = null;
			}
		}
		return turns;
	}

}
