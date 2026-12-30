<!--
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
-->
<!-- 用大模型补充表和列的注释（docs/specs/2026-12-30-schema-annotation-spec.md 第 7.2 节） -->
<template>
	<section class="pa-6">
		<header class="d-flex align-center justify-space-between mb-4 ga-4">
			<div>
				<v-btn
					variant="text"
					size="small"
					prepend-icon="mdi-arrow-left"
					class="text-none mb-1 px-0"
					@click="goBack"
				>
					返回数据源
				</v-btn>
				<h1 class="text-h5 font-weight-bold text-slate-900">
					注释补充：{{ datasourceName }}
				</h1>
			</div>
			<div class="d-flex ga-3">
				<v-btn
					variant="outlined"
					prepend-icon="mdi-download"
					class="text-none bg-white"
					:href="exportUrl"
				>
					导出 CSV
				</v-btn>
				<v-btn
					color="primary"
					prepend-icon="mdi-auto-fix"
					class="text-none px-6"
					elevation="0"
					:loading="submitting"
					:disabled="jobActive"
					@click="generateDialog = true"
				>
					{{ jobActive ? '生成中...' : '生成注释' }}
				</v-btn>
			</div>
		</header>

		<v-card variant="flat" border class="rounded-lg mb-4 pa-4">
			<div class="text-body-2 text-medium-emphasis mb-3">
				这个页面用大模型为缺少注释的表和列补写说明。注释写得越清楚，问数时越容易找对表和列。
			</div>
			<div class="d-flex flex-wrap ga-4">
				<div
					v-for="(step, index) in steps"
					:key="step.title"
					class="d-flex align-start ga-2"
					style="flex: 1 1 220px"
				>
					<v-avatar
						size="24"
						:color="index === currentStep ? 'primary' : 'grey-lighten-2'"
						class="text-caption font-weight-bold"
						>{{ index + 1 }}</v-avatar
					>
					<div>
						<div
							class="text-body-2 font-weight-medium"
							:class="index === currentStep ? 'text-primary' : ''"
						>
							{{ step.title }}
						</div>
						<div class="text-caption text-medium-emphasis">
							{{ step.text }}
						</div>
					</div>
				</div>
			</div>
			<v-alert
				type="info"
				variant="tonal"
				density="compact"
				class="mt-4 text-caption"
			>
				{{ advice }}
			</v-alert>
		</v-card>

		<v-card v-if="job" variant="flat" border class="rounded-lg mb-4 pa-4">
			<div class="d-flex align-center ga-3">
				<v-icon :color="jobColor">{{ jobIcon }}</v-icon>
				<div class="text-body-2 flex-grow-1" style="min-width: 0">
					<div class="font-weight-medium">最近一次生成</div>
					<div class="text-medium-emphasis text-truncate" :title="jobText">
						{{ jobText }}
					</div>
				</div>
			</div>
			<v-progress-linear
				v-if="jobActive"
				class="mt-3"
				color="primary"
				rounded
				height="6"
				:model-value="jobPercent ?? 0"
				:indeterminate="jobPercent === null"
			/>
		</v-card>

		<v-expansion-panels class="mb-4" variant="accordion">
			<v-expansion-panel>
				<v-expansion-panel-title>
					<span class="font-weight-medium">库级推断</span>
					<span class="text-medium-emphasis ml-3 text-truncate">{{
						database.domain || '尚未生成'
					}}</span>
				</v-expansion-panel-title>
				<v-expansion-panel-text>
					<div class="text-caption text-medium-emphasis mb-3">
						{{ FIELD_HELP.database }}
					</div>
					<v-text-field
						v-model="database.domain"
						label="业务领域"
						density="compact"
						variant="outlined"
					/>
					<v-textarea
						v-model="conventionsText"
						label="命名约定（一行一条）"
						rows="3"
						density="compact"
						variant="outlined"
					/>
					<v-textarea
						v-model="abbreviationsText"
						label="缩写（一行一个，如 cst=客户）"
						rows="3"
						density="compact"
						variant="outlined"
					/>
					<div class="d-flex justify-end">
						<v-btn
							color="primary"
							variant="tonal"
							class="text-none"
							:loading="savingDatabase"
							@click="saveDatabase"
						>
							保存（之后生成时使用）
						</v-btn>
					</div>
				</v-expansion-panel-text>
			</v-expansion-panel>
		</v-expansion-panels>

		<v-card
			v-if="isEmpty"
			variant="flat"
			border
			class="rounded-lg pa-8 text-center"
		>
			<v-icon size="40" color="primary" class="mb-3">mdi-auto-fix</v-icon>
			<div class="text-h6 mb-2">还没有生成注释</div>
			<div class="text-body-2 text-medium-emphasis mb-4">
				点击"生成注释"，大模型会读取表结构、抽样数据和这个数据源绑定的业务知识，为每张表和每一列写出候选说明。<br />
				生成的注释先进入"待审核"，你采用之后才会影响问数查询。
			</div>
			<v-btn
				color="primary"
				prepend-icon="mdi-auto-fix"
				class="text-none px-6"
				elevation="0"
				:disabled="jobActive"
				@click="generateDialog = true"
			>
				{{ jobActive ? '生成中...' : '生成注释' }}
			</v-btn>
		</v-card>

		<v-row v-else>
			<v-col cols="12" md="4">
				<v-card variant="flat" border class="rounded-lg">
					<div class="pa-3 d-flex flex-column ga-2">
						<v-text-field
							v-model="keyword"
							placeholder="搜索表名"
							density="compact"
							variant="outlined"
							hide-details
							prepend-inner-icon="mdi-magnify"
							clearable
							@update:model-value="reloadTables"
						/>
						<div class="d-flex ga-2">
							<v-select
								v-model="statusFilter"
								:items="statusOptions"
								label="状态"
								density="compact"
								variant="outlined"
								hide-details
								clearable
								@update:model-value="reloadTables"
							/>
							<v-select
								v-model="confidenceFilter"
								:items="confidenceOptions"
								label="置信度"
								density="compact"
								variant="outlined"
								hide-details
								clearable
								@update:model-value="reloadTables"
							/>
						</div>
					</div>
					<v-divider />
					<v-list
						density="compact"
						class="py-0"
						style="max-height: 60vh; overflow-y: auto"
					>
						<v-list-item
							v-for="table in tables"
							:key="table.tableName"
							:active="table.tableName === selectedTable"
							color="primary"
							@click="selectTable(table.tableName)"
						>
							<v-list-item-title class="text-body-2">{{
								table.tableName
							}}</v-list-item-title>
							<v-list-item-subtitle class="text-caption">
								待审核 {{ table.pending }} 条 · 置信度 高 {{ table.high }} / 中
								{{ table.medium }} / 低 {{ table.low }}
								<span v-if="table.stale"> · 过期 {{ table.stale }}</span>
							</v-list-item-subtitle>
						</v-list-item>
						<v-list-item v-if="!tables.length && !loadingTables">
							<v-list-item-title class="text-medium-emphasis text-body-2"
								>没有符合筛选条件的表</v-list-item-title
							>
						</v-list-item>
					</v-list>
					<v-divider />
					<div class="d-flex align-center justify-space-between pa-2">
						<span class="text-caption text-medium-emphasis"
							>共 {{ tableTotal }} 张表</span
						>
						<v-pagination
							v-model="page"
							:length="pageCount"
							density="compact"
							total-visible="3"
							@update:model-value="loadTables"
						/>
					</div>
				</v-card>
			</v-col>

			<v-col cols="12" md="8">
				<v-card v-if="selectedTable" variant="flat" border class="rounded-lg">
					<div class="d-flex align-center justify-space-between pa-3">
						<div class="font-weight-medium">{{ selectedTable }}</div>
						<div class="d-flex ga-2">
							<v-btn
								size="small"
								variant="tonal"
								color="success"
								class="text-none"
								@click="batchAccept('HIGH')"
							>
								采用本表全部高置信度
							</v-btn>
							<v-btn
								size="small"
								variant="tonal"
								color="primary"
								class="text-none"
								@click="batchAccept()"
							>
								采用本表全部
							</v-btn>
						</div>
					</div>
					<v-divider />
					<div class="text-caption text-medium-emphasis px-3 py-2">
						逐行检查"候选描述"：对的点"采用"，不对的点"修改"写成正确的说明，没用的点"拒绝"。只有"已采用"的注释会用于问数查询。
					</div>
					<v-divider />
					<v-table density="compact">
						<thead>
							<tr>
								<th style="width: 16%">列</th>
								<th style="width: 18%">
									原注释
									<v-icon size="14"
										>mdi-help-circle-outline<v-tooltip
											activator="parent"
											location="top"
											max-width="320"
											>{{ FIELD_HELP.originalComment }}</v-tooltip
										></v-icon
									>
								</th>
								<th>
									候选描述
									<v-icon size="14"
										>mdi-help-circle-outline<v-tooltip
											activator="parent"
											location="top"
											max-width="320"
											>{{ FIELD_HELP.description }}</v-tooltip
										></v-icon
									>
								</th>
								<th style="width: 9%">
									置信度
									<v-icon size="14"
										>mdi-help-circle-outline<v-tooltip
											activator="parent"
											location="top"
											max-width="320"
											>{{ FIELD_HELP.confidence }}</v-tooltip
										></v-icon
									>
								</th>
								<th style="width: 9%">
									状态
									<v-icon size="14"
										>mdi-help-circle-outline<v-tooltip
											activator="parent"
											location="top"
											max-width="320"
											>{{ FIELD_HELP.status }}</v-tooltip
										></v-icon
									>
								</th>
								<th style="width: 150px" class="text-right">操作</th>
							</tr>
						</thead>
						<tbody>
							<tr v-for="row in rows" :key="row.id">
								<td class="text-body-2">
									<span v-if="row.scope === 'TABLE'" class="font-weight-medium"
										>（表）</span
									>
									<span v-else>{{ row.columnName }}</span>
									<div
										v-if="row.role"
										class="text-caption text-medium-emphasis"
									>
										{{ roleLabel(row.role) }}
									</div>
								</td>
								<td class="text-body-2 text-medium-emphasis">
									{{ row.originalComment || '—' }}
								</td>
								<td class="text-body-2 py-2">
									<template v-if="editingId === row.id">
										<v-text-field
											v-model="editDescription"
											density="compact"
											variant="outlined"
											hide-details
											class="mb-1"
										/>
										<v-text-field
											v-model="editSynonyms"
											density="compact"
											variant="outlined"
											hide-details
											placeholder="同义词，逗号分隔"
										/>
									</template>
									<template v-else>
										<div>{{ row.description }}</div>
										<div
											v-if="row.synonyms"
											class="text-caption text-medium-emphasis"
										>
											又称：{{ row.synonyms }}
										</div>
										<div
											v-if="row.grain"
											class="text-caption text-medium-emphasis"
										>
											粒度：{{ row.grain }}
										</div>
										<div
											v-if="evidenceOf(row).length"
											class="text-caption text-medium-emphasis"
											:title="evidenceOf(row).join('\n')"
										>
											依据：{{ evidenceOf(row).join('；') }}
										</div>
									</template>
								</td>
								<td>
									<v-chip
										v-if="row.confidence"
										size="x-small"
										:color="CONFIDENCE_COLOR[row.confidence]"
										variant="tonal"
									>
										{{ CONFIDENCE_LABEL[row.confidence] }}
									</v-chip>
									<span v-else class="text-caption text-medium-emphasis"
										>人工</span
									>
								</td>
								<td class="text-caption">{{ STATUS_LABEL[row.status] }}</td>
								<td class="text-right">
									<template v-if="editingId === row.id">
										<v-btn
											size="x-small"
											variant="text"
											color="primary"
											@click="saveEdit(row)"
											>保存</v-btn
										>
										<v-btn
											size="x-small"
											variant="text"
											@click="editingId = null"
											>取消</v-btn
										>
									</template>
									<template v-else>
										<v-btn
											v-if="row.status !== 'ACCEPTED' && row.status !== 'STALE'"
											size="x-small"
											variant="text"
											color="success"
											@click="act(row, 'ACCEPT')"
										>
											采用
										</v-btn>
										<v-btn
											v-if="row.status !== 'REJECTED'"
											size="x-small"
											variant="text"
											color="error"
											@click="act(row, 'REJECT')"
										>
											拒绝
										</v-btn>
										<v-btn size="x-small" variant="text" @click="startEdit(row)"
											>修改</v-btn
										>
									</template>
								</td>
							</tr>
						</tbody>
					</v-table>
				</v-card>
				<v-card
					v-else
					variant="flat"
					border
					class="rounded-lg pa-8 text-center text-medium-emphasis"
				>
					从左侧选择一张表查看注释
				</v-card>
			</v-col>
		</v-row>

		<v-dialog v-model="generateDialog" max-width="560">
			<v-card>
				<v-card-title>生成注释</v-card-title>
				<v-card-text>
					<v-alert
						type="warning"
						variant="tonal"
						density="compact"
						class="mb-4"
						>{{ advice }}</v-alert
					>
					<div class="text-body-2 font-weight-medium mb-1">生成范围</div>
					<v-radio-group
						v-model="generateScope"
						density="compact"
						hide-details
						class="mb-1"
					>
						<v-radio value="MISSING" label="只补缺少注释的表和列（推荐）" />
						<v-radio
							value="ALL"
							label="全部表和列（已有注释的也重新生成候选）"
						/>
					</v-radio-group>
					<div class="text-caption text-medium-emphasis mb-3 ml-2">
						生成的注释都是候选，不会覆盖数据库里的原注释，也不会直接影响查询。
					</div>
					<v-checkbox
						v-model="autoAcceptHigh"
						label="高置信度的注释自动采用"
						density="compact"
						hide-details
					/>
					<div class="text-caption text-medium-emphasis mb-2 ml-10">
						勾选后，置信度为"高"的注释不用审核直接生效；不勾选则全部需要你逐条确认。
					</div>
					<v-checkbox
						v-model="hideComments"
						label="评估模式：生成时隐藏原注释"
						density="compact"
						hide-details
					/>
					<div class="text-caption text-medium-emphasis ml-10">
						用来检验模型猜得准不准：不让模型看原注释，生成后把"候选描述"和"原注释"对比。建议第一次使用时勾选，并且不要勾选自动采用。
					</div>
				</v-card-text>
				<v-card-actions>
					<v-spacer />
					<v-btn variant="text" @click="generateDialog = false">取消</v-btn>
					<v-btn
						color="primary"
						variant="flat"
						:loading="submitting"
						@click="generate"
						>开始生成</v-btn
					>
				</v-card-actions>
			</v-card>
		</v-dialog>
	</section>
</template>

<script setup lang="ts">
import schemaAnnotationService from '@/services/schemaAnnotation';
import datasourceService from '@/services/datasource';
import {
	abbreviationsToText,
	adviceText,
	annotationJobProgress,
	annotationJobText,
	CONFIDENCE_COLOR,
	CONFIDENCE_LABEL,
	FIELD_HELP,
	isAnnotationJobActive,
	parseDatabaseSummary,
	parseEvidence,
	roleLabel,
	STATUS_LABEL,
	textToAbbreviations,
	type AnnotationJob,
	type SchemaAnnotation,
	type TableSummary,
} from '@/utils/schemaAnnotation';

const route = useRoute();
const router = useRouter();
const { $tip } = useNuxtApp();

const datasourceId = computed(() => Number(route.params.id));
const datasourceName = ref('');
const model = ref<string | null>(null);
const job = ref<AnnotationJob | null>(null);
const submitting = ref(false);
const generateDialog = ref(false);
const generateScope = ref<'MISSING' | 'ALL'>('MISSING');
const autoAcceptHigh = ref(false);
const hideComments = ref(false);

const tables = ref<TableSummary[]>([]);
const tableTotal = ref(0);
const loadingTables = ref(false);
const page = ref(1);
const PAGE_SIZE = 50;
const keyword = ref('');
const statusFilter = ref<string | null>(null);
const confidenceFilter = ref<string | null>(null);
const selectedTable = ref<string | null>(null);
const rows = ref<SchemaAnnotation[]>([]);
const editingId = ref<number | null>(null);
const editDescription = ref('');
const editSynonyms = ref('');

const database = reactive<{ domain: string }>({ domain: '' });
const conventionsText = ref('');
const abbreviationsText = ref('');
const savingDatabase = ref(false);

const statusOptions = [
	{ title: '待审核', value: 'PENDING' },
	{ title: '已采用', value: 'ACCEPTED' },
	{ title: '已拒绝', value: 'REJECTED' },
	{ title: '已过期', value: 'STALE' },
];
const confidenceOptions = [
	{ title: '高', value: 'HIGH' },
	{ title: '中', value: 'MEDIUM' },
	{ title: '低', value: 'LOW' },
];

const advice = computed(() => adviceText(model.value));
const jobActive = computed(() => isAnnotationJobActive(job.value));
const hasAnnotations = ref(false);
const isEmpty = computed(() => !hasAnnotations.value && !loadingTables.value);
const steps = [
	{
		title: '生成注释',
		text: '点右上角"生成注释"，大模型为表和列写出候选说明。',
	},
	{
		title: '逐表审核',
		text: '在左侧选表，对每条候选描述点"采用""修改"或"拒绝"。',
	},
	{
		title: '自动生效',
		text: '采用或修改后自动同步到向量库，之后的问数查询就会用到。',
	},
];
const currentStep = computed(() =>
	!hasAnnotations.value ? 0 : tables.value.some((t) => t.pending > 0) ? 1 : 2,
);
const jobText = computed(() => annotationJobText(job.value));
const jobPercent = computed(() => annotationJobProgress(job.value));
const jobColor = computed(() =>
	job.value?.status === 'FAILED'
		? 'error'
		: job.value?.status === 'SUCCEEDED'
			? 'success'
			: 'primary',
);
const jobIcon = computed(() =>
	job.value?.status === 'FAILED'
		? 'mdi-alert-circle'
		: job.value?.status === 'SUCCEEDED'
			? 'mdi-check-circle'
			: 'mdi-progress-clock',
);
const pageCount = computed(() =>
	Math.max(1, Math.ceil(tableTotal.value / PAGE_SIZE)),
);
const exportUrl = computed(() =>
	schemaAnnotationService.exportUrl(datasourceId.value),
);

function tipError(error: unknown, fallback: string) {
	$tip(error instanceof Error && error.message ? error.message : fallback, {
		color: 'error',
		icon: 'mdi-alert-circle',
	});
}

function evidenceOf(row: SchemaAnnotation) {
	return parseEvidence(row.evidence);
}

function goBack() {
	router.push({
		path: '/system/data-sources',
		query: route.query.agentId ? { agentId: route.query.agentId } : {},
	});
}

// ── 生成任务 ────────────────────────────────────────────────────────────────

let pollTimer: ReturnType<typeof setTimeout> | null = null;
let disposed = false;

function stopPolling() {
	if (pollTimer) clearTimeout(pollTimer);
	pollTimer = null;
}

function applyJob(next: AnnotationJob | null) {
	const wasActive = isAnnotationJobActive(job.value);
	job.value = next;
	if (wasActive && next && !isAnnotationJobActive(next)) {
		if (next.status === 'SUCCEEDED') $tip('注释生成完成');
		else
			$tip(annotationJobText(next), {
				color: 'error',
				icon: 'mdi-alert-circle',
			});
		loadTables();
		loadDatabase();
	}
	stopPolling();
	if (isAnnotationJobActive(next) && !disposed)
		pollTimer = setTimeout(pollStatus, 3000);
}

async function pollStatus() {
	try {
		const res = await schemaAnnotationService.status(datasourceId.value);
		if (disposed) return;
		model.value = res.data?.model ?? null;
		applyJob(res.data?.job ?? null);
	} catch {
		if (jobActive.value && !disposed) pollTimer = setTimeout(pollStatus, 3000);
	}
}

async function generate() {
	submitting.value = true;
	try {
		const res = await schemaAnnotationService.generate(datasourceId.value, {
			scope: generateScope.value,
			hideComments: hideComments.value,
			autoAcceptHigh: autoAcceptHigh.value,
		});
		generateDialog.value = false;
		$tip(res.message || '已开始生成注释');
		applyJob(res.data ?? null);
	} catch (error) {
		tipError(error, '提交生成任务失败');
	} finally {
		submitting.value = false;
	}
}

// ── 表和注释 ────────────────────────────────────────────────────────────────

async function loadTables() {
	loadingTables.value = true;
	try {
		const res = await schemaAnnotationService.tables(datasourceId.value, {
			status: statusFilter.value || undefined,
			confidence: confidenceFilter.value || undefined,
			keyword: keyword.value || undefined,
			page: page.value,
			size: PAGE_SIZE,
		});
		tables.value = res.data?.items ?? [];
		tableTotal.value = res.data?.total ?? 0;
		if (tableTotal.value > 0) hasAnnotations.value = true;
		else if (!statusFilter.value && !confidenceFilter.value && !keyword.value)
			hasAnnotations.value = false;
		if (!selectedTable.value && tables.value.length)
			selectTable(tables.value[0]!.tableName);
	} catch (error) {
		tipError(error, '获取表列表失败');
	} finally {
		loadingTables.value = false;
	}
}

function reloadTables() {
	page.value = 1;
	loadTables();
}

async function selectTable(name: string) {
	selectedTable.value = name;
	editingId.value = null;
	try {
		const res = await schemaAnnotationService.table(datasourceId.value, name);
		rows.value = res.data ?? [];
	} catch (error) {
		tipError(error, '获取注释失败');
	}
}

async function refreshSelected() {
	if (selectedTable.value) await selectTable(selectedTable.value);
	await loadTables();
}

async function act(row: SchemaAnnotation, action: 'ACCEPT' | 'REJECT') {
	try {
		await schemaAnnotationService.update(datasourceId.value, row.id, {
			action,
		});
		await refreshSelected();
	} catch (error) {
		tipError(error, '保存失败');
	}
}

function startEdit(row: SchemaAnnotation) {
	editingId.value = row.id;
	editDescription.value = row.description;
	editSynonyms.value = row.synonyms ?? '';
}

async function saveEdit(row: SchemaAnnotation) {
	try {
		await schemaAnnotationService.update(datasourceId.value, row.id, {
			action: 'EDIT',
			description: editDescription.value,
			synonyms: editSynonyms.value,
		});
		editingId.value = null;
		$tip('已保存，正在同步到向量');
		await refreshSelected();
	} catch (error) {
		tipError(error, '保存失败');
	}
}

async function batchAccept(confidence?: 'HIGH') {
	if (!selectedTable.value) return;
	try {
		const res = await schemaAnnotationService.batch(datasourceId.value, {
			action: 'ACCEPT',
			tableName: selectedTable.value,
			confidence,
		});
		$tip(res.message || '已采用');
		await refreshSelected();
	} catch (error) {
		tipError(error, '批量操作失败');
	}
}

// ── 库级推断 ────────────────────────────────────────────────────────────────

async function loadDatabase() {
	try {
		const res = await schemaAnnotationService.database(datasourceId.value);
		const summary = parseDatabaseSummary(res.data?.description);
		database.domain = summary.domain ?? '';
		conventionsText.value = summary.conventions.join('\n');
		abbreviationsText.value = abbreviationsToText(summary.abbreviations);
	} catch {
		// 没有库级推断时保持空
	}
}

async function saveDatabase() {
	savingDatabase.value = true;
	try {
		await schemaAnnotationService.updateDatabase(datasourceId.value, {
			domain: database.domain,
			conventions: conventionsText.value
				.split('\n')
				.map((line) => line.trim())
				.filter(Boolean),
			abbreviations: textToAbbreviations(abbreviationsText.value),
		});
		$tip('库级推断已保存');
	} catch (error) {
		tipError(error, '保存库级推断失败');
	} finally {
		savingDatabase.value = false;
	}
}

onMounted(async () => {
	try {
		const all = await datasourceService.getAllDatasource();
		datasourceName.value =
			all.find((d) => d.id === datasourceId.value)?.name ??
			String(datasourceId.value);
	} catch {
		datasourceName.value = String(datasourceId.value);
	}
	pollStatus();
	loadTables();
	loadDatabase();
});

onBeforeUnmount(() => {
	disposed = true;
	stopPolling();
});
</script>
