package com.example.priceparser;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

@ActiveProfiles("local-diagnostics")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"parser.seed-demo-urls=false", "parser.schedule-initial-delay=1h",
                "parser.results-file=target/test-diagnostics-results.jsonl"})
class DiagnosticsIntegrationTest {
    @LocalServerPort private int port;
    @Autowired private Environment environment;
    @Autowired private DataSource dataSource;

    @Test
    void exposesLocalThreadDumpAndHttpMetrics() {
        assertThat(environment.getProperty("server.address")).isEqualTo("127.0.0.1");
        RestClient client = RestClient.create("http://127.0.0.1:" + port);
        assertThat(client.get().uri("/actuator/health").retrieve().body(JsonNode.class)
                .path("status").asString()).isEqualTo("UP");
        JsonNode parsed = client.post().uri("/api/parse").contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("urls", List.of("http://127.0.0.1:" + port + "/demo-shop/products/1")))
                .retrieve().body(JsonNode.class);
        assertThat(parsed.get(0).path("status").asString()).isEqualTo("SUCCESS");
        client.get().uri("/answer").retrieve().toBodilessEntity();
        JsonNode dump = client.get().uri("/actuator/threaddump").retrieve().body(JsonNode.class);
        assertThat(dump.path("threads").isArray()).isTrue();
        assertThat(dump.path("threads").size()).isPositive();
        boolean workerFound = false;
        for (JsonNode thread : dump.path("threads")) {
            String name = thread.path("threadName").asString();
            if (name.startsWith("parser-worker-")) {
                workerFound = true;
                System.out.println("CHECK THREAD " + name + " " + thread.path("threadState").asString());
            }
        }
        assertThat(workerFound).isTrue();
        System.out.println("CHECK /actuator/health 200 UP; /actuator/threaddump 200, threads=" + dump.path("threads").size());
        JsonNode http = client.get().uri("/actuator/metrics/http.server.requests").retrieve().body(JsonNode.class);
        assertThat(http.path("name").asString()).isEqualTo("http.server.requests");
        System.out.println("CHECK /actuator/metrics/http.server.requests=" + http.path("measurements"));
    }

    @Test
    void createsPriceIndexesAndUsesPriceIndexForAscendingOrder() throws Exception {
        try (var conn = dataSource.getConnection(); var st = conn.createStatement()) {
            List<String> indexes = new ArrayList<>();
            try (var rows = st.executeQuery("SELECT DISTINCT INDEX_NAME FROM INFORMATION_SCHEMA.INDEX_COLUMNS WHERE TABLE_NAME='PRICE_RECORD'")) {
                while (rows.next()) indexes.add(rows.getString(1));
            }
            System.out.println("CHECK H2 INDEXES " + indexes);
            assertThat(indexes).contains("IDX_PRICE_RECORD_PRICE_ID", "IDX_PRICE_RECORD_PARSED_ID",
                    "IDX_PRICE_RECORD_URL_ID", "IDX_PRICE_RECORD_URL");
            try (var rows = st.executeQuery("EXPLAIN SELECT * FROM PRICE_RECORD ORDER BY PRICE ASC, ID ASC FETCH FIRST 20 ROWS ONLY")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).containsIgnoringCase("IDX_PRICE_RECORD_PRICE_ID");
                System.out.println("CHECK H2 EXPLAIN " + rows.getString(1).replace('\n', ' '));
            }
        }
    }
}
