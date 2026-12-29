import com.alibaba.cloud.ai.dataagent.bo.DbConfigBO;
import com.alibaba.cloud.ai.dataagent.connector.accessor.AccessorFactory;
import com.alibaba.cloud.ai.dataagent.connector.ddl.DdlFactory;
import com.alibaba.cloud.ai.dataagent.connector.impls.mysql.MySQLDBAccessor;
import com.alibaba.cloud.ai.dataagent.connector.impls.mysql.MysqlJdbcConnectionPool;
import com.alibaba.cloud.ai.dataagent.connector.impls.mysql.MysqlJdbcDdl;
import com.alibaba.cloud.ai.dataagent.connector.pool.DBConnectionPoolFactory;
import com.alibaba.cloud.ai.dataagent.dto.datasource.SchemaInitRequest;
import com.alibaba.cloud.ai.dataagent.properties.DataAgentProperties;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaInitProgress;
import com.alibaba.cloud.ai.dataagent.service.schema.SchemaServiceImpl;
import com.alibaba.cloud.ai.dataagent.service.schema.TableMetadataService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.document.Document;

import java.io.UncheckedIOException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/** 复用正式的表家族、列样本、外键和文档转换逻辑，只替换最后的向量写入步骤。 */
class SchemaDocuments {
    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        var input = json.readTree(System.in);
        var schema = input.get("schema").asText();
        var config = DbConfigBO.builder()
                .url("jdbc:mysql://127.0.0.1:3306/" + schema + "?useUnicode=true&characterEncoding=utf-8&useSSL=false")
                .username(input.get("user").asText()).password(input.get("password").asText())
                .connectionType("jdbc").dialectType("mysql").schema(schema).build();
        var request = new SchemaInitRequest();
        request.setDbConfig(config);
        request.setTables(List.of(json.treeToValue(input.get("tables"), String[].class)));
        var ddl = new DdlFactory(List.of(new MysqlJdbcDdl()));
        var pools = new DBConnectionPoolFactory(List.of(new MysqlJdbcConnectionPool()));
        var accessors = new AccessorFactory(List.of(new MySQLDBAccessor(ddl, pools) {}));
        var executor = Executors.newFixedThreadPool(6);
        try {
            var service = new SchemaServiceImpl(executor, accessors, new TableMetadataService(accessors, json),
                    null, null, new DataAgentProperties(), null) {
                @Override
                protected List<Document> replaceSchemaDocuments(Integer id, List<Document> columns,
                        List<Document> tables, SchemaInitProgress progress) {
                    for (var group : List.of(tables, columns)) {
                        for (var doc : group) {
                            try {
                                System.out.println("SCHEMA_DOC " + json.writeValueAsString(
                                        Map.of("content", doc.getText(), "metadata", doc.getMetadata())));
                            } catch (IOException ex) {
                                throw new UncheckedIOException(ex);
                            }
                        }
                    }
                    return List.of();
                }
            };
            if (!service.schema(input.get("datasourceId").asInt(), request)) {
                throw new IllegalStateException("Schema extraction failed");
            }
        } finally {
            executor.shutdownNow();
        }
    }
}
