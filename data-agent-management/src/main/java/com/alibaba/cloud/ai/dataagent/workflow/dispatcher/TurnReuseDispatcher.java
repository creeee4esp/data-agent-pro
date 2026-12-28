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

import static com.alibaba.cloud.ai.dataagent.constant.Constant.FOLLOW_UP_DECISION;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.PLANNER_NODE;
import static com.alibaba.cloud.ai.dataagent.constant.Constant.SCHEMA_RECALL_NODE;

/**
 * 复用成功进入规划；还原失败（路线已改为 FULL）走完整流程（spec 6.5）。
 */
public class TurnReuseDispatcher implements EdgeAction {

	@Override
	public String apply(OverAllState state) {
		return isReuse(state) ? PLANNER_NODE : SCHEMA_RECALL_NODE;
	}

	/** 路线是否为复用。QueryEnhanceDispatcher 也用它 */
	static boolean isReuse(OverAllState state) {
		FollowUpDecision decision = StateUtil.getObjectValue(state, FOLLOW_UP_DECISION, FollowUpDecision.class,
				(FollowUpDecision) null);
		return decision != null && decision.isReuse();
	}

}
