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
package com.alibaba.cloud.ai.dataagent.prompt;

import org.springframework.ai.chat.prompt.PromptTemplate;

/**
 * Prompt constant class, dynamically loads prompt files
 *
 * @author zhangshenghang
 */
public class PromptConstant {

	// schema-completion：agentic schema linking 的补全阶段
	public static PromptTemplate getSchemaCompletionPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("schema-completion"));
	}

	// intent-recognition
	public static PromptTemplate getIntentRecognitionPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("intent-recognition"));
	}

	public static PromptTemplate getContextSummaryPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("context-summary"));
	}

	public static PromptTemplate getRewindRouterPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("rewind-router"));
	}

	// evidence-query-rewrite
	public static PromptTemplate getEvidenceQueryRewritePromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("evidence-query-rewrite"));
	}

	// agent-knowledge.txt
	public static PromptTemplate getAgentKnowledgePromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("agent-knowledge"));
	}

	public static PromptTemplate getQueryEnhancementPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("query-enhancement"));
	}

	// feasibility-assessment
	public static PromptTemplate getFeasibilityAssessmentPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("feasibility-assessment"));
	}

	// 走不下去时说明原因（docs/specs/2026-12-30-turn-context-and-stop-explain-spec.md 第 4.3 节）
	public static PromptTemplate getStopExplainPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("stop-explain"));
	}

	// 只问之前某一轮的结果时用保存的结果回答（docs/specs/2026-12-30-follow-up-reuse-v2-spec.md）
	public static PromptTemplate getResultAnswerPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("result-answer"));
	}

	public static PromptTemplate getMixSelectorPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("mix-selector"));
	}

	public static PromptTemplate getSemanticConsistencyPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("semantic-consistency"));
	}

	public static PromptTemplate getNewSqlGeneratorPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("new-sql-generate"));
	}

	public static PromptTemplate getPlannerPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("planner"));
	}

	public static PromptTemplate getReportGeneratorPlainPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("report-generator-plain"));
	}

	public static PromptTemplate getSqlErrorFixerPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("sql-error-fixer"));
	}

	public static PromptTemplate getPythonGeneratorPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("python-generator"));
	}

	public static PromptTemplate getPythonAnalyzePromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("python-analyze"));
	}

	public static PromptTemplate getBusinessKnowledgePromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("business-knowledge"));
	}

	public static PromptTemplate getSemanticModelPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("semantic-model"));
	}

	public static PromptTemplate getJsonFixPromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("json-fix"));
	}

	public static PromptTemplate getDataViewAnalyzePromptTemplate() {
		return new PromptTemplate(PromptLoader.loadPrompt("data-view-analyze"));
	}

}
