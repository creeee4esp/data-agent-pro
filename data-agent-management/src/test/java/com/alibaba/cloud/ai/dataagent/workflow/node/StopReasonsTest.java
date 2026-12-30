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
package com.alibaba.cloud.ai.dataagent.workflow.node;

import com.alibaba.cloud.ai.dataagent.common.TestFixtures;
import com.alibaba.cloud.ai.dataagent.dto.schema.SchemaDTO;
import com.alibaba.cloud.ai.graph.OverAllState;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static com.alibaba.cloud.ai.dataagent.constant.Constant.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class StopReasonsTest {

	private static OverAllState state(Map<String, Object> values) {
		OverAllState state = new OverAllState();
		state.updateState(values);
		return state;
	}

	private static Map<String, Object> understood() {
		Map<String, Object> values = new HashMap<>();
		values.put(QUERY_ENHANCE_NODE_OUTPUT, TestFixtures.createQueryEnhanceDTO("q"));
		return values;
	}

	@Test
	void writtenReasonWins() {
		Map<String, Object> values = understood();
		values.put(STOP_REASON, StopReasons.of(SQL_GENERATE_NODE, StopReasons.SQL_RETRY_UNCHANGED, "d"));
		values.put(PLAN_VALIDATION_STATUS, false);

		StopReasons.Resolved resolved = StopReasons.resolve(state(values));

		assertEquals(StopReasons.SQL_RETRY_UNCHANGED, resolved.reason());
		assertEquals("d", resolved.detail());
	}

	@Test
	void infersFromStateWhenNothingWritten() {
		Map<String, Object> python = understood();
		python.put(PYTHON_IS_SUCCESS, false);
		python.put(PYTHON_EXECUTE_NODE_OUTPUT, "ZeroDivisionError");
		assertEquals(StopReasons.PYTHON_RETRY_EXHAUSTED, StopReasons.resolve(state(python)).reason());
		assertEquals("ZeroDivisionError", StopReasons.resolve(state(python)).detail());

		Map<String, Object> plan = understood();
		plan.put(PLAN_VALIDATION_STATUS, false);
		plan.put(PLAN_VALIDATION_ERROR, "invalid tool");
		assertEquals(StopReasons.PLAN_REPAIR_EXHAUSTED, StopReasons.resolve(state(plan)).reason());

		Map<String, Object> sql = understood();
		sql.put(SQL_GENERATE_COUNT, 3);
		assertEquals(StopReasons.SQL_RETRY_EXHAUSTED, StopReasons.resolve(state(sql)).reason());

		assertEquals(StopReasons.QUERY_UNDERSTANDING_FAILED, StopReasons.resolve(state(Map.of())).reason());

		assertEquals(StopReasons.TABLE_SELECTION_FAILED, StopReasons.resolve(state(understood())).reason());

		Map<String, Object> other = understood();
		other.put(TABLE_RELATION_OUTPUT, new SchemaDTO());
		assertEquals(StopReasons.UNKNOWN, StopReasons.resolve(state(other)).reason());
	}

	@Test
	void detailIsTruncated() {
		String detail = (String) StopReasons.of("n", "r", "x".repeat(2000)).get("detail");

		assertEquals(StopReasons.DETAIL_MAX_CHARS, detail.length());
	}

}
