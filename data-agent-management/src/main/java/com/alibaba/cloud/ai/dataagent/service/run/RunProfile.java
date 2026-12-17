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
package com.alibaba.cloud.ai.dataagent.service.run;

import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;
import java.util.LinkedHashMap;
import java.util.Map;

/** 实验标签只由进程内调用者提供，不接受 HTTP 请求覆盖读者范围。 */
public record RunProfile(String experiment, String group, String question, String dataset, String datasource,
		String workflowVersion) {

	private static final ContextKey<RunProfile> KEY = ContextKey.named("experiment-profile");

	public Scope open() {
		return Context.current().with(KEY, this).makeCurrent();
	}

	static Map<String, Object> snapshot(DataAgentProperties p, String workflow, String agent, String session,
			String linking) {
		var profile = Context.current().get(KEY);
		var data = new LinkedHashMap<String, Object>();
		data.put("version", 2);
		data.put("agent", agent);
		data.put("session", session);
		data.put("mode", profile == null ? "online" : "offline");
		data.put("source", workflow);
		if (profile != null) {
			data.put("experiment", profile.experiment());
			data.put("group", profile.group());
			data.put("question", profile.question());
			data.put("dataset", profile.dataset());
			data.put("datasource", profile.datasource());
			data.put("workflow_version", profile.workflowVersion());
		}
		data.put("commit", System.getProperty("dataagent.build.commit", "unknown"));
		data.put("dirty", System.getProperty("dataagent.build.dirty", "unknown"));
		data.put("java", Runtime.version().toString());
		data.put("app", version(RunJournal.class));
		data.put("spring_ai", version(org.springframework.ai.chat.model.ChatModel.class));
		data.put("graph", version(com.alibaba.cloud.ai.graph.RunnableConfig.class));
		data.put("schema_linking_config", linking);
		data.put("table_top_k", p.getVectorStore().getTableTopkLimit());
		data.put("chart", p.isEnableSqlResultChart());
		data.put("sql_retries", p.getMaxSqlRetryCount());
		data.put("completion_tools", p.getSchemaLinking().getCompletionTools());
		data.put("join_graph", p.getSchemaLinking().getJoinGraph().isEnabled());
		data.put("hybrid", p.getVectorStore().isEnableHybridSearch());
		data.put("knowledge_child_top_k", p.getAgentKnowledge().getParentChild().getChildTopK());
		data.put("rerank", p.getAgentKnowledge().getRerank().isEnabled());
		data.put("interactions", p.getRunRecording().isInteractionsEnabled());
		return data;
	}

	private static String version(Class<?> type) {
		return java.util.Objects.toString(type.getPackage().getImplementationVersion(), "unknown");
	}
}
