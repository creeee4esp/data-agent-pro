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
package com.alibaba.cloud.ai.dataagent.service.vector;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.BulkRequest;
import co.elastic.clients.elasticsearch.core.BulkResponse;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.bulk.BulkResponseItem;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.elasticsearch.client.Request;
import org.elasticsearch.client.Response;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.elasticsearch.ElasticsearchAiSearchFilterExpressionConverter;
import org.springframework.ai.vectorstore.elasticsearch.ElasticsearchVectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

/** Elasticsearch：用原生客户端做按条件查询和 update_by_query。 */
class ElasticsearchVectorStoreExtension implements VectorStoreExtension {

	/** 只改 metadata 里给定的键：ctx._source.metadata[key] = value。 */
	private static final String UPDATE_SCRIPT = "for (entry in params.changes.entrySet()) "
			+ "{ ctx._source.metadata[entry.getKey()] = entry.getValue(); }";

	private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

	/**
	 * 修正 Spring AI 1.1.2 对"不等于"的转换：原实现生成 {@code metadata.key: NOT value}，query_string
	 * 无法解析。 这里改成 {@code (*:* NOT metadata.key:value)}，没有这个字段的文档也算"不等于"。
	 */
	static final class FilterConverter extends ElasticsearchAiSearchFilterExpressionConverter {

		@Override
		protected void doExpression(Filter.Expression expression, StringBuilder context) {
			if (expression.type() == Filter.ExpressionType.NE) {
				context.append("(*:* NOT ");
				convertOperand(expression.left(), context);
				convertOperand(expression.right(), context);
				context.append(")");
				return;
			}
			super.doExpression(expression, context);
		}

	}

	@Override
	public boolean supports(VectorStore vectorStore) {
		return vectorStore instanceof ElasticsearchVectorStore;
	}

	/**
	 * 按条件精确查询，结果按 {@link DocumentFilterOrder#ORDER} 排序。
	 * <p>
	 * ES 的过滤查询没有相似度参与，命中文档的先后取决于索引内部结构，同一批数据可能每次不同。这里在返回前统一排序， 与内存向量库的
	 * {@code findByFilter} 保持一致，让拼出的 schema / prompt 可复现。
	 * <p>
	 * 注意：{@code size(limit)} 在排序之前执行。调用方按"覆盖全部匹配"设置 limit 时结果与内存实现完全一致； 匹配数超过 limit 时，先取哪
	 * limit 条仍由 ES 决定。
	 * @param vectorStore Elasticsearch 向量库
	 * @param filter metadata 过滤条件
	 * @param limit 最多返回条数
	 * @return 排好序的文档
	 */
	@Override
	public List<Document> findByFilter(VectorStore vectorStore, Filter.Expression filter, int limit) {
		ElasticsearchVectorStore store = (ElasticsearchVectorStore) vectorStore;
		String query = new FilterConverter().convertExpression(filter);
		try {
			return client(store)
				.search(search -> search.index(indexName(store))
					.query(q -> q.queryString(qs -> qs.query(query)))
					.size(limit), Document.class)
				.hits()
				.hits()
				.stream()
				.map(hit -> hit.source())
				.filter(Objects::nonNull)
				.sorted(DocumentFilterOrder.ORDER)
				.limit(limit)
				.toList();
		}
		catch (IOException ex) {
			throw new IllegalStateException("Elasticsearch metadata query failed", ex);
		}
	}

	@Override
	public boolean supportsMetadataUpdate() {
		return true;
	}

	@Override
	public int updateMetadata(VectorStore vectorStore, Filter.Expression filter, Map<String, Object> changes) {
		ElasticsearchVectorStore store = (ElasticsearchVectorStore) vectorStore;
		String query = new FilterConverter().convertExpression(filter);
		Map<String, JsonData> params = new HashMap<>();
		params.put("changes", JsonData.of(changes));
		try {
			Long updated = client(store)
				.updateByQuery(u -> u.index(indexName(store))
					.query(q -> q.queryString(qs -> qs.query(query)))
					.script(s -> s.source(UPDATE_SCRIPT).params(params))
					// 立即刷新：开关改完后下一次检索就能看到
					.refresh(true))
				.updated();
			return updated == null ? 0 : updated.intValue();
		}
		catch (IOException ex) {
			throw new IllegalStateException("Elasticsearch metadata update failed", ex);
		}
	}

	/** 分页读取时每页的文档数 */
	static final int PAGE_SIZE = 1_000;

	/** 只取这几个字段，不取向量 */
	private static final List<String> SOURCE_FIELDS = List.of("id", "content", "metadata");

	/**
	 * 用 point in time + search_after 分页读出全部匹配文档，不受 10,000 条窗口限制，结果按
	 * {@link DocumentFilterOrder#ORDER} 排序。
	 */
	@Override
	public List<Document> findAllByFilter(VectorStore vectorStore, Filter.Expression filter) {
		ElasticsearchVectorStore store = (ElasticsearchVectorStore) vectorStore;
		ElasticsearchClient client = client(store);
		String query = new FilterConverter().convertExpression(filter);
		String index = indexName(store);
		List<Document> documents = new ArrayList<>();
		String pitId = null;
		try {
			pitId = openPointInTime(client, index);
			List<FieldValue> after = null;
			while (true) {
				final String pit = pitId;
				final List<FieldValue> searchAfter = after;
				SearchResponse<Document> response = client.search(s -> {
					s.pit(p -> p.id(pit).keepAlive(t -> t.time("2m")))
						.query(q -> q.queryString(qs -> qs.query(query)))
						.source(src -> src.filter(f -> f.includes(SOURCE_FIELDS)))
						.sort(so -> so.field(f -> f.field("_shard_doc")))
						.size(PAGE_SIZE);
					if (searchAfter != null) {
						s.searchAfter(searchAfter);
					}
					return s;
				}, Document.class);
				List<Hit<Document>> hits = response.hits().hits();
				for (Hit<Document> hit : hits) {
					if (hit.source() != null) {
						documents.add(hit.source());
					}
				}
				if (hits.size() < PAGE_SIZE) {
					break;
				}
				after = hits.get(hits.size() - 1).sort();
				if (response.pitId() != null) {
					pitId = response.pitId();
				}
			}
		}
		catch (IOException ex) {
			throw new IllegalStateException("Elasticsearch paged metadata query failed", ex);
		}
		finally {
			if (pitId != null) {
				try {
					closePointInTime(client, pitId);
				}
				catch (IOException | RuntimeException ignored) {
					// point in time 到期后会自动释放
				}
			}
		}
		documents.sort(DocumentFilterOrder.ORDER);
		return documents;
	}

	/** 按文档 ID 合并 metadata：bulk update，每个文档一个脚本更新，立即刷新。 */
	@Override
	public int mergeMetadataById(VectorStore vectorStore, Map<String, Map<String, Object>> changesById) {
		if (changesById.isEmpty()) {
			return 0;
		}
		ElasticsearchVectorStore store = (ElasticsearchVectorStore) vectorStore;
		String index = indexName(store);
		BulkRequest.Builder bulk = new BulkRequest.Builder().refresh(Refresh.True);
		for (Map.Entry<String, Map<String, Object>> entry : changesById.entrySet()) {
			Map<String, JsonData> params = Map.of("changes", JsonData.of(entry.getValue()));
			bulk.operations(op -> op.update(u -> u.index(index)
				.id(entry.getKey())
				.action(a -> a.script(s -> s.source(UPDATE_SCRIPT).params(params)))));
		}
		try {
			BulkResponse response = client(store).bulk(bulk.build());
			int updated = 0;
			for (BulkResponseItem item : response.items()) {
				if (item.error() == null) {
					updated++;
				}
				else if (!"document_missing_exception".equals(item.error().type())) {
					throw new IllegalStateException(
							"Elasticsearch metadata update failed for " + item.id() + ": " + item.error().reason());
				}
			}
			return updated;
		}
		catch (IOException ex) {
			throw new IllegalStateException("Elasticsearch metadata update failed", ex);
		}
	}

	/**
	 * 用低层 REST 打开/关闭 PIT：新版客户端要求响应带 {@code shards} 字段，ES 8.12 及更早的
	 * {@code _pit} 响应只有 {@code id}，走 typed API 会反序列化失败。
	 */
	private static String openPointInTime(ElasticsearchClient client, String index) throws IOException {
		if (client._transport() instanceof RestClientTransport restTransport) {
			Request request = new Request("POST", "/" + index + "/_pit");
			request.addParameter("keep_alive", "2m");
			Response response = restTransport.restClient().performRequest(request);
			JsonNode body = OBJECT_MAPPER.readTree(response.getEntity().getContent());
			String id = body.path("id").asText(null);
			if (id == null || id.isEmpty()) {
				throw new IllegalStateException("Elasticsearch open point in time returned no id");
			}
			return id;
		}
		return client.openPointInTime(p -> p.index(index).keepAlive(t -> t.time("2m"))).id();
	}

	private static void closePointInTime(ElasticsearchClient client, String pitId) throws IOException {
		if (client._transport() instanceof RestClientTransport restTransport) {
			Request request = new Request("DELETE", "/_pit");
			request.setJsonEntity(OBJECT_MAPPER.writeValueAsString(Map.of("id", pitId)));
			restTransport.restClient().performRequest(request);
			return;
		}
		client.closePointInTime(c -> c.id(pitId));
	}

	private static ElasticsearchClient client(ElasticsearchVectorStore store) {
		return store.<ElasticsearchClient>getNativeClient()
			.orElseThrow(() -> new IllegalStateException("Elasticsearch native client is unavailable"));
	}

	private static String indexName(ElasticsearchVectorStore store) {
		return store.createObservationContextBuilder("metadata-query").build().getCollectionName();
	}

}
