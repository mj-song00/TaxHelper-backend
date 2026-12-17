package lawpal.lawpal.domain.law.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import lawpal.lawpal.common.response.ApiResponse;
import lawpal.lawpal.domain.chunk.controller.LawHistoryController;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "TAXHELPER_HISTORY_TEST_URL",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/taxhelper_history_sync_test")
class LawHistorySyncServiceTest {
    private static final String LAW_ID = "999991";
    private static final LocalDate NEW_DAY = LocalDate.of(2099, 1, 1);
    private static DriverManagerDataSource dataSource;
    private static NamedParameterJdbcTemplate jdbc;

    @BeforeAll
    static void prepareDatabase() throws Exception {
        dataSource = new DriverManagerDataSource(System.getenv("TAXHELPER_HISTORY_TEST_URL"),
                System.getenv("TAXHELPER_HISTORY_TEST_USER"), System.getenv("TAXHELPER_HISTORY_TEST_PASSWORD"));
        try (var connection = dataSource.getConnection()) {
            assertEquals("taxhelper_history_sync_test", connection.getCatalog());
            try (var statement = connection.createStatement()) {
                statement.execute(new ClassPathResource("database/law_history_v1.sql")
                        .getContentAsString(StandardCharsets.UTF_8));
                statement.execute(new ClassPathResource("database/law_history_lookup_v2.sql")
                        .getContentAsString(StandardCharsets.UTF_8));
            }
        }
        jdbc = new NamedParameterJdbcTemplate(dataSource);
    }

    @Test
    void savesScheduledVersionReusesArticleAndFallsBackToLastCheck() throws Exception {
        jdbc.update("delete from law_history.lookup_check where law_id=:id", Map.of("id", LAW_ID));
        jdbc.update("""
                insert into law_history.coverage values (:id, date '2021-12-15', date '2026-12-15')
                on conflict do nothing
                """, Map.of("id", LAW_ID));

        HttpClient http = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenAnswer(invocation -> {
                    HttpRequest request = invocation.getArgument(0);
                    String query = request.uri().getQuery();
                    if (request.uri().getPath().endsWith("lawSearch.do")) {
                        assertTrue(query.contains("nw=1,2,3"));
                        when(response.body()).thenReturn("""
                                {"LawSearch":{"totalCnt":"2","law":[
                                  {"법령ID":"999991","법령일련번호":"999992","시행일자":"20990101",
                                   "현행연혁코드":"시행예정","공포일자":"20261201","공포번호":"2"},
                                  {"법령ID":"999991","법령일련번호":"999991","시행일자":"20240101",
                                   "현행연혁코드":"현행","공포일자":"20231201","공포번호":"1"}
                                ]}}
                                """);
                    } else {
                        boolean future = query.contains("efYd=20990101");
                        when(response.body()).thenReturn("""
                                {"법령":{"기본정보":{"법령ID":"999991","법령명_한글":"검증법","시행일자":"%s",
                                  "공포일자":"%s","공포번호":"%s"},"조문":{"조문단위":[
                                    {"조문여부":"조문","조문번호":"1","조문내용":"제1조 목적"},
                                    {"조문여부":"조문","조문번호":"2","조문내용":"제2조",
                                     "항":{"항번호":"①","호":[{"호번호":"1.","목":{"목번호":"가.","목내용":[["%s"]]}}]}}
                                  ]}}}
                                """.formatted(future ? "20990101" : "20240101", future ? "20261201" : "20231201",
                                future ? "2" : "1", future ? "바뀐 목" : "기존 목"));
                    }
                    return response;
                });

        LawHistorySyncService service = new LawHistorySyncService(jdbc, new DataSourceTransactionManager(dataSource),
                new ObjectMapper(), "https://www.law.go.kr/DRF/lawSearch.do?OC=test-value", http);
        LawHistoryController controller = new LawHistoryController(jdbc, service);
        LocalDate oldDay = LocalDate.of(2026, 12, 15);
        var current = service.synchronize(LAW_ID, oldDay);
        var future = service.synchronize(LAW_ID, NEW_DAY);
        assertEquals("CHECKED", current.state());
        assertEquals("CHECKED", future.state());
        assertNotEquals(current.versionIds(), future.versionIds());
        assertEquals(3, jdbc.queryForObject("select count(*) from law_history.article where law_id=:id",
                Map.of("id", LAW_ID), Integer.class));
        // 일괄 적재기의 동일한 조문 JSON과 같은 해시를 사용해야 기존 데이터를 공유할 수 있습니다.
        assertEquals("bbd2cd032a4edb96970d50367467922b53e7d5488851352e36a2e3da9f396242",
                jdbc.queryForObject("""
                        select content_hash from law_history.article
                        where law_id=:id and search_text like '%바뀐 목'
                        """, Map.of("id", LAW_ID), String.class));

        var result = controller.getLawHistory(LAW_ID, NEW_DAY, null, "바뀐 목", 1, 10);
        assertEquals(200, result.getStatusCode().value());
        Map<?, ?> data = (Map<?, ?>) ((ApiResponse<?>) result.getBody()).getData();
        assertEquals(true, ((Map<?, ?>) data.get("version")).get("scheduled"));
        assertEquals("CACHED", ((Map<?, ?>) data.get("sync")).get("status"));
        assertEquals(1L, data.get("totalElements"));

        jdbc.update("""
                update law_history.lookup_check
                set checked_at = checked_at - interval '11 minutes', attempted_at = attempted_at - interval '11 minutes'
                where law_id=:id and as_of=:day
                """, Map.of("id", LAW_ID, "day", NEW_DAY));
        doThrow(new IOException("테스트 연결 실패")).when(http)
                .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        var fallback = service.synchronize(LAW_ID, NEW_DAY);
        assertEquals("STALE", fallback.state());
        assertEquals(future.versionIds(), fallback.versionIds());
        assertTrue(fallback.lastCheckedAt().isBefore(future.lastCheckedAt()));
        var cachedFallback = controller.getLawHistory(LAW_ID, NEW_DAY, null, "바뀐 목", 1, 10);
        assertEquals(200, cachedFallback.getStatusCode().value());
        Map<?, ?> fallbackData = (Map<?, ?>) ((ApiResponse<?>) cachedFallback.getBody()).getData();
        assertEquals("STALE", ((Map<?, ?>) fallbackData.get("sync")).get("status"));
        assertEquals(fallback.lastCheckedAt().toString(), ((Map<?, ?>) fallbackData.get("sync")).get("lastCheckedAt"));
        assertEquals("NOT_CHECKED", service.synchronize(LAW_ID, LocalDate.of(2021, 12, 14)).state());
    }

    @Test
    void discoversRequestedNewLawAndDistinguishesMissingFromUnavailable() throws Exception {
        String newLawId = "999993";
        String unknownId = "999994";
        Map<String, String> fixture = Map.of("id", newLawId, "unknown", unknownId);
        jdbc.update("delete from law_history.lookup_check where law_id in (:id, :unknown)", fixture);
        jdbc.update("""
                delete from law_history.version_article
                where version_id in (select id from law_history.version where law_id=:id)
                """, fixture);
        jdbc.update("delete from law_history.version where law_id=:id", fixture);
        jdbc.update("delete from law_history.article where law_id=:id", fixture);
        assertEquals(0, jdbc.queryForObject("select count(*) from law_history.coverage where law_id=:id",
                fixture, Integer.class));

        HttpClient http = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenAnswer(invocation -> {
                    HttpRequest request = invocation.getArgument(0);
                    String query = request.uri().getQuery();
                    if (query.contains("LID=" + newLawId)) {
                        when(response.body()).thenReturn("""
                                {"LawSearch":{"totalCnt":"1","law":{
                                  "법령ID":"999993","법령일련번호":"999993","시행일자":"20990101",
                                  "현행연혁코드":"시행예정","공포일자":"20261201","공포번호":"3"
                                }}}
                                """);
                    } else if (query.contains("MST=999993")) {
                        assertTrue(query.contains("efYd=20990101"));
                        when(response.body()).thenReturn("""
                                {"법령":{"기본정보":{"법령ID":"999993","법령명_한글":"신규 검증법",
                                  "시행일자":"20990101","공포일자":"20261201","공포번호":"3"},
                                  "조문":{"조문단위":{"조문여부":"조문","조문번호":"1","조문내용":"제1조 목적"}}}}
                                """);
                    } else {
                        assertTrue(query.contains("LID=" + unknownId));
                        when(response.body()).thenReturn("{\"LawSearch\":{\"totalCnt\":\"0\"}}");
                    }
                    return response;
                });

        LawHistorySyncService service = new LawHistorySyncService(jdbc, new DataSourceTransactionManager(dataSource),
                new ObjectMapper(), "https://www.law.go.kr/DRF/lawSearch.do?OC=test-value", http);
        LawHistoryController controller = new LawHistoryController(jdbc, service);

        assertEquals(404, controller.getLawHistory(newLawId, NEW_DAY.minusDays(1), null, null, 1, 10)
                .getStatusCode().value());
        assertEquals(0, jdbc.queryForObject("select count(*) from law_history.version where law_id=:id",
                fixture, Integer.class));

        var result = controller.getLawHistory(newLawId, NEW_DAY, null, null, 1, 10);
        assertEquals(200, result.getStatusCode().value());
        Map<?, ?> data = (Map<?, ?>) ((ApiResponse<?>) result.getBody()).getData();
        assertEquals("신규 검증법", ((Map<?, ?>) data.get("version")).get("name"));
        assertEquals(true, ((Map<?, ?>) data.get("version")).get("scheduled"));
        assertEquals("CHECKED", ((Map<?, ?>) data.get("sync")).get("status"));
        assertEquals(1, jdbc.queryForObject("select count(*) from law_history.version where law_id=:id",
                fixture, Integer.class));
        assertEquals(1, jdbc.queryForObject("select count(*) from law_history.article where law_id=:id",
                fixture, Integer.class));

        var cached = controller.getLawHistory(newLawId, NEW_DAY, null, null, 1, 10);
        Map<?, ?> cachedData = (Map<?, ?>) ((ApiResponse<?>) cached.getBody()).getData();
        assertEquals("CACHED", ((Map<?, ?>) cachedData.get("sync")).get("status"));
        var missing = controller.getLawHistory(unknownId, NEW_DAY, null, null, 1, 10);
        assertEquals(404, missing.getStatusCode().value());
        assertEquals("CHECKED", ((Map<?, ?>) ((Map<?, ?>) missing.getBody()).get("sync")).get("status"));
        assertEquals(0, jdbc.queryForObject("select count(*) from law_history.version where law_id=:unknown",
                fixture, Integer.class));
        verify(http, times(4)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    }
}
