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
package com.alibaba.cloud.ai.dataagent.workflow.dispatcher;

import com.alibaba.cloud.ai.dataagent.service.followup.FollowUpDecision;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.EdgeAction;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.FINAL_ANSWER;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.FOLLOW_UP_DECISION;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SCHEMA_RECALL_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.TURN_REUSE_NODE;
import static com.alibaba.cloud.ai.graph.StateGraph.END;

/**
 * 用结果回答之后：回答了就结束；结果不够时按"修改"处理，能沿用表就去追问复用，否则走完整流程（follow-up-reuse-v2 spec）。
 */
public class ResultAnswerDispatcher implements EdgeAction {

	@Override
	public String apply(OverAllState state) {
		if (state.value(FINAL_ANSWER).map(Object::toString).filter(s -> !s.isBlank()).isPresent()) {
			return END;
		}
		return TurnReuseDispatcher.isReuse(state) ? TURN_REUSE_NODE : SCHEMA_RECALL_NODE;
	}

	/** 路线是否为"用结果回答"。QueryEnhanceDispatcher 也用它 */
	static boolean isResultAnswer(OverAllState state) {
		FollowUpDecision decision = StateUtil.getObjectValue(state, FOLLOW_UP_DECISION, FollowUpDecision.class,
				(FollowUpDecision) null);
		return decision != null && FollowUpDecision.EXECUTED_RESULT.equals(decision.getExecuted());
	}

}
