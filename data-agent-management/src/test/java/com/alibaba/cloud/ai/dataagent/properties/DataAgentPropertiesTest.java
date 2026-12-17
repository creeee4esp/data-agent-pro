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
package com.alibaba.cloud.ai.dataagent.properties;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class DataAgentPropertiesTest {

	@Test
	void modelObservabilityDefaultsToDisabled() {
		assertFalse(new DataAgentProperties().getModelObservability().isEnabled());
		assertFalse(new DataAgentProperties().getModelObservability().isSchemaToolsEnabled());
		assertEquals(DataAgentProperties.UsageMode.LEGACY,
				new DataAgentProperties().getModelObservability().getUsageMode());
	}

	@Test
	void usageModeBindsOnlyKnownValues() {
		String prefix = "spring.ai.alibaba.data-agent.model-observability";
		var source = new MapConfigurationPropertySource(Map.of(prefix + ".usage-mode", "model"));
		var target = Bindable.of(DataAgentProperties.ModelObservability.class);
		assertEquals(DataAgentProperties.UsageMode.MODEL, new Binder(source).bind(prefix, target).get().getUsageMode());
		source.put(prefix + ".usage-mode", "both");
		assertThrows(BindException.class, () -> new Binder(source).bind(prefix, target));
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void modelObservabilityBindsFromProjectPrefix(boolean enabled) {
		String prefix = "spring.ai.alibaba.data-agent";
		var source = new MapConfigurationPropertySource(Map.of(prefix + ".model-observability.enabled", enabled,
				prefix + ".model-observability.schema-tools-enabled", enabled));
		var properties = new Binder(source).bind(prefix, Bindable.of(DataAgentProperties.class)).get();
		assertEquals(enabled, properties.getModelObservability().isEnabled());
		assertEquals(enabled, properties.getModelObservability().isSchemaToolsEnabled());
	}

	@Test
	void defaultChartTimeoutAllowsStructuredOutputRepair() {
		DataAgentProperties properties = new DataAgentProperties();

		assertEquals(15000L, properties.getEnrichSqlResultTimeout());
	}

}
