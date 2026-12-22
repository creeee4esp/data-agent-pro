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

import com.alibaba.cloud.ai.dataagent.dto.prompt.SemanticConsistencyDTO;
import com.alibaba.cloud.ai.dataagent.dto.prompt.SqlGenerationDTO;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.dataagent.util.StateUtil;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.USER_STEERING;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromptHelperSteeringTest {

	@AfterEach
	void tearDown() {
		PromptLoader.clearCache();
	}

	private static SchemaDTO emptySchema() {
		SchemaDTO schema = new SchemaDTO();
		schema.setName("db");
		schema.setTable(new ArrayList<>());
		return schema;
	}

	private static Map<String, Object> entry(int seq, String text) {
		Map<String, Object> entry = new HashMap<>();
		entry.put("seq", seq);
		entry.put("text", text);
		entry.put("atNode", "SQL_GENERATE_NODE");
		return entry;
	}

	@Test
	void appendSteering_noSteering_returnsPromptUnchanged() {
		assertEquals("prompt", PromptHelper.appendSteering("prompt", null));
		assertEquals("prompt", PromptHelper.appendSteering("prompt", Collections.emptyList()));
		assertEquals("prompt", PromptHelper.appendSteering("prompt", Arrays.asList("  ", null)));
	}

	@Test
	void appendSteering_listsHintsInOrderInsideTag() {
		String result = PromptHelper.appendSteering("prompt", Arrays.asList("扣掉退款", "按月汇总"));

		assertTrue(result.startsWith("prompt"));
		assertTrue(result.contains("<user_steering>"));
		assertTrue(result.contains("</user_steering>"));
		assertTrue(result.indexOf("1. 扣掉退款") < result.indexOf("2. 按月汇总"), result);
		assertTrue(result.contains("不能覆盖"), result);
	}

	@Test
	void getSteeringTexts_readsTextsInOrder() {
		OverAllState state = new OverAllState();
		state.registerKeyAndStrategy(USER_STEERING, new ReplaceStrategy());
		assertTrue(StateUtil.getSteeringTexts(state).isEmpty());

		List<Map<String, Object>> steering = Arrays.asList(entry(1, "A"), entry(2, "B"));
		state.updateState(Map.of(USER_STEERING, steering));

		assertEquals(Arrays.asList("A", "B"), StateUtil.getSteeringTexts(state));
	}

	@Test
	void sqlPrompts_includeSteeringOnlyWhenPresent() {
		SqlGenerationDTO dto = SqlGenerationDTO.builder()
			.query("q")
			.schemaDTO(emptySchema())
			.evidence("e")
			.executionDescription("d")
			.dialect("mysql")
			.build();
		assertTrue(!PromptHelper.buildNewSqlGeneratorPrompt(dto).contains("<user_steering>"));

		dto.setUserSteering(Collections.singletonList("用 refund 表"));
		assertTrue(PromptHelper.buildNewSqlGeneratorPrompt(dto).contains("用 refund 表"));

		dto.setSql("select 1");
		dto.setExceptionMessage("err");
		assertTrue(PromptHelper.buildSqlErrorFixerPrompt(dto).contains("用 refund 表"));
	}

	@Test
	void semanticPrompt_includesSteeringOnlyWhenPresent() {
		SemanticConsistencyDTO dto = SemanticConsistencyDTO.builder()
			.dialect("mysql")
			.sql("select 1")
			.executionDescription("d")
			.schemaInfo("s")
			.userQuery("q")
			.evidence("e")
			.build();
		assertTrue(!PromptHelper.buildSemanticConsistenPrompt(dto).contains("<user_steering>"));

		dto.setUserSteering(Collections.singletonList("扣掉退款"));
		assertTrue(PromptHelper.buildSemanticConsistenPrompt(dto).contains("扣掉退款"));
	}

}
