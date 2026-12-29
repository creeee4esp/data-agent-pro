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
package com.alibaba.cloud.ai.dataagent.controller;

import com.alibaba.cloud.ai.dataagent.dto.datasource.ToggleDatasourceDTO;
import com.alibaba.cloud.ai.dataagent.dto.datasource.UpdateDatasourceTablesDTO;
import com.alibaba.cloud.ai.dataagent.entity.AgentDatasource;
import com.alibaba.cloud.ai.dataagent.entity.SchemaInitJob;
import com.alibaba.cloud.ai.dataagent.enums.SchemaInitJobStatus;
import com.alibaba.cloud.ai.dataagent.exception.InternalServerException;
import com.alibaba.cloud.ai.dataagent.exception.InvalidInputException;
import com.alibaba.cloud.ai.dataagent.service.datasource.AgentDatasourceService;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaInitJobService;
import com.alibaba.cloud.ai.dataagent.vo.ApiResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AgentDatasourceControllerTest {

	@Mock
	private AgentDatasourceService agentDatasourceService;

	@Mock
	private SchemaInitJobService schemaInitJobService;

	private AgentDatasourceController controller;

	@BeforeEach
	void setUp() {
		controller = new AgentDatasourceController(agentDatasourceService, schemaInitJobService);
	}

	@Test
	void initSchema_submitsJobAndReturnsIt() {
		AgentDatasource ds = new AgentDatasource();
		ds.setDatasourceId(1);
		ds.setSelectTables(List.of("users", "orders"));
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(ds);
		SchemaInitJob job = SchemaInitJob.builder().id(9L).status("PENDING").build();
		when(schemaInitJobService.submit(1L, 1, List.of("users", "orders"), SchemaInitJobStatus.Trigger.MANUAL,
				SchemaInitJobStatus.Mode.INCREMENTAL))
			.thenReturn(new SchemaInitJobService.Submission(job, true));

		ApiResponse<SchemaInitJob> result = controller.initSchema(1L, "INCREMENTAL");

		assertTrue(result.isSuccess());
		assertSame(job, result.getData());
		assertEquals("已开始同步", result.getMessage());
	}

	@Test
	void initSchema_activeJobExists_returnsThatJob() {
		AgentDatasource ds = new AgentDatasource();
		ds.setDatasourceId(1);
		ds.setSelectTables(List.of("users"));
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(ds);
		SchemaInitJob running = SchemaInitJob.builder().id(3L).status("RUNNING").build();
		when(schemaInitJobService.submit(1L, 1, List.of("users"), SchemaInitJobStatus.Trigger.MANUAL,
				SchemaInitJobStatus.Mode.INCREMENTAL))
			.thenReturn(new SchemaInitJobService.Submission(running, false));

		ApiResponse<SchemaInitJob> result = controller.initSchema(1L, "INCREMENTAL");

		assertSame(running, result.getData());
		assertEquals("已有同步任务在进行", result.getMessage());
	}

	@Test
	void initSchema_submitFails_throwsException() {
		AgentDatasource ds = new AgentDatasource();
		ds.setDatasourceId(1);
		ds.setSelectTables(List.of("users"));
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(ds);
		when(schemaInitJobService.submit(any(), any(), any(), any(), any()))
			.thenThrow(new IllegalStateException("db down"));

		assertThrows(InternalServerException.class, () -> controller.initSchema(1L, "INCREMENTAL"));
	}

	@Test
	void initSchema_noActiveDatasource_throwsInvalidInput() {
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenThrow(new IllegalStateException("none"));

		assertThrows(InvalidInputException.class, () -> controller.initSchema(1L, "INCREMENTAL"));
		verifyNoInteractions(schemaInitJobService);
	}

	@Test
	void getInitStatus_returnsLatestJobOfActiveDatasource() {
		AgentDatasource ds = new AgentDatasource();
		ds.setDatasourceId(4);
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(ds);
		SchemaInitJob job = SchemaInitJob.builder().id(5L).build();
		when(schemaInitJobService.latest(4)).thenReturn(job);

		assertSame(job, controller.getInitStatus(1L).getData());
	}

	@Test
	void getInitStatus_noActiveDatasource_returnsNull() {
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenThrow(new IllegalStateException("none"));

		ApiResponse<SchemaInitJob> result = controller.getInitStatus(1L);

		assertTrue(result.isSuccess());
		assertNull(result.getData());
	}

	@Test
	void initSchema_nullDatasourceId_throwsException() {
		AgentDatasource ds = new AgentDatasource();
		ds.setDatasourceId(null);
		ds.setSelectTables(List.of("users"));
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(ds);

		assertThrows(InvalidInputException.class, () -> controller.initSchema(1L, "INCREMENTAL"));
	}

	@Test
	void initSchema_emptyTables_throwsException() {
		AgentDatasource ds = new AgentDatasource();
		ds.setDatasourceId(1);
		ds.setSelectTables(List.of());
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(ds);

		assertThrows(InvalidInputException.class, () -> controller.initSchema(1L, "INCREMENTAL"));
	}

	@Test
	void getAgentDatasource_success_returnsDatasources() {
		AgentDatasource ds = new AgentDatasource(1L, 1);
		when(agentDatasourceService.getAgentDatasource(1L)).thenReturn(List.of(ds));

		ApiResponse<List<AgentDatasource>> result = controller.getAgentDatasource(1L);

		assertTrue(result.isSuccess());
		assertEquals(1, result.getData().size());
	}

	@Test
	void getActiveAgentDatasource_success_returnsActiveDatasource() {
		AgentDatasource ds = new AgentDatasource(1L, 1);
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(ds);

		ApiResponse<AgentDatasource> result = controller.getActiveAgentDatasource(1L);

		assertTrue(result.isSuccess());
		assertEquals(1L, result.getData().getAgentId());
	}

	@Test
	void addDatasourceToAgent_success_returnsCreatedAssociation() {
		AgentDatasource ds = new AgentDatasource(1L, 5);
		when(agentDatasourceService.addDatasourceToAgent(1L, 5)).thenReturn(ds);

		ApiResponse<AgentDatasource> result = controller.addDatasourceToAgent(1L, 5);

		assertTrue(result.isSuccess());
		assertEquals(5, result.getData().getDatasourceId());
	}

	@Test
	void updateDatasourceTables_success_returnsSuccess() {
		UpdateDatasourceTablesDTO dto = new UpdateDatasourceTablesDTO();
		dto.setDatasourceId(1);
		dto.setTables(List.of("users", "orders"));
		SchemaInitJob job = SchemaInitJob.builder().id(4L).build();
		when(schemaInitJobService.submit(1L, 1, List.of("users", "orders"), SchemaInitJobStatus.Trigger.TABLES_SAVED,
				SchemaInitJobStatus.Mode.INCREMENTAL))
			.thenReturn(new SchemaInitJobService.Submission(job, true));

		ApiResponse<SchemaInitJob> result = controller.updateDatasourceTables(1L, dto);

		assertTrue(result.isSuccess());
		assertSame(job, result.getData());
		verify(agentDatasourceService).updateDatasourceTables(1L, 1, List.of("users", "orders"));
	}

	@Test
	void updateDatasourceTables_syncSubmitFails_stillReportsTheSave() {
		UpdateDatasourceTablesDTO dto = new UpdateDatasourceTablesDTO();
		dto.setDatasourceId(1);
		dto.setTables(List.of("users"));
		when(schemaInitJobService.submit(any(), any(), any(), any(), any())).thenThrow(new IllegalStateException("x"));

		ApiResponse<SchemaInitJob> result = controller.updateDatasourceTables(1L, dto);

		assertTrue(result.isSuccess());
		assertNull(result.getData());
	}

	@Test
	void initSchema_fullMode_isPassedThrough() {
		AgentDatasource ds = new AgentDatasource();
		ds.setDatasourceId(1);
		ds.setSelectTables(List.of("users"));
		when(agentDatasourceService.getCurrentAgentDatasource(1L)).thenReturn(ds);
		when(schemaInitJobService.submit(1L, 1, List.of("users"), SchemaInitJobStatus.Trigger.MANUAL,
				SchemaInitJobStatus.Mode.FULL))
			.thenReturn(new SchemaInitJobService.Submission(SchemaInitJob.builder().id(2L).build(), true));

		assertTrue(controller.initSchema(1L, "full").isSuccess());
		assertThrows(InvalidInputException.class, () -> controller.initSchema(1L, "other"));
	}

	@Test
	void updateDatasourceTables_nullTables_defaultsToEmptyList() {
		UpdateDatasourceTablesDTO dto = new UpdateDatasourceTablesDTO();
		dto.setDatasourceId(1);
		dto.setTables(null);

		ApiResponse<?> result = controller.updateDatasourceTables(1L, dto);

		assertTrue(result.isSuccess());
		verify(agentDatasourceService).updateDatasourceTables(1L, 1, List.of());
		// 选表为空时不同步
		verifyNoInteractions(schemaInitJobService);
	}

	@Test
	void removeDatasourceFromAgent_success_returnsSuccess() {
		ApiResponse<?> result = controller.removeDatasourceFromAgent(1L, 5);

		assertTrue(result.isSuccess());
		verify(agentDatasourceService).removeDatasourceFromAgent(1L, 5);
	}

	@Test
	void toggleDatasource_enable_returnsEnabled() {
		ToggleDatasourceDTO dto = new ToggleDatasourceDTO();
		dto.setDatasourceId(1);
		dto.setIsActive(true);
		AgentDatasource ds = new AgentDatasource(1L, 1);
		when(agentDatasourceService.toggleDatasourceForAgent(1L, 1, true)).thenReturn(ds);

		ApiResponse<AgentDatasource> result = controller.toggleDatasourceForAgent(1L, dto);

		assertTrue(result.isSuccess());
		assertNotNull(result.getData());
	}

	@Test
	void toggleDatasource_nullIsActive_throwsException() {
		ToggleDatasourceDTO dto = new ToggleDatasourceDTO();
		dto.setDatasourceId(1);
		dto.setIsActive(null);

		assertThrows(InternalServerException.class, () -> controller.toggleDatasourceForAgent(1L, dto));
	}

	@Test
	void toggleDatasource_nullDatasourceId_throwsException() {
		ToggleDatasourceDTO dto = new ToggleDatasourceDTO();
		dto.setDatasourceId(null);
		dto.setIsActive(true);

		assertThrows(InternalServerException.class, () -> controller.toggleDatasourceForAgent(1L, dto));
	}

}
