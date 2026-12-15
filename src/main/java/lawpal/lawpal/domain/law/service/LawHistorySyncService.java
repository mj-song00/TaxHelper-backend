package lawpal.lawpal.domain.law.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class LawHistorySyncService {

    private static final Logger log = LoggerFactory.getLogger(LawHistorySyncService.class);
    private static final URI API = URI.create("https://www.law.go.kr/DRF/");
    private static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;
    private static final Duration CACHE_TTL = Duration.ofMinutes(10);
    private static final Duration RETRY_DELAY = Duration.ofMinutes(1);
    private static final Duration REQUEST_BUDGET = Duration.ofSeconds(8);
    private static final LocalDate HISTORY_START = LocalDate.of(2021, 12, 15);
    private static final List<List<String>> CONTENT_FIELDS = List.of(
            List.of("조문여부", "조문번호", "조문가지번호", "조문제목", "조문내용"),
            List.of("항번호", "항내용"), List.of("호번호", "호가지번호", "호내용"), List.of("목번호", "목내용"));
    private static final List<String> CHILD_FIELDS = List.of("항", "호", "목");

    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ObjectMapper mapper;
    private final HttpClient http;
    private final String credential;

    @Autowired
    public LawHistorySyncService(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                                 ObjectMapper mapper, @Value("${api.url:}") String configuredListUrl) {
        this(jdbc, transactionManager, mapper, configuredListUrl,
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
    }

    LawHistorySyncService(NamedParameterJdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                          ObjectMapper mapper, String configuredListUrl, HttpClient http) {
        this.jdbc = jdbc;
        this.http = http;
        this.transaction = new TransactionTemplate(transactionManager);
        this.mapper = mapper.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.credential = UriComponentsBuilder.fromUriString(configuredListUrl)
                .build().getQueryParams().getFirst("OC");
    }

    public record Check(String state, Instant lastCheckedAt, List<Long> versionIds) {
    }

    private record StoredCheck(Instant checkedAt, Instant attemptedAt, List<Long> versionIds) {
    }

    private record SourceVersion(String mst, LocalDate effectiveOn, String status,
                                 LocalDate publishedOn, String publicationNumber) {
    }

    private record ArticleTree(Map<String, Object> body, Map<String, Object> metadata, String text) {
    }

    public Check synchronize(String lawId, LocalDate asOf) {
        Map<String, Object> params = Map.of("lawId", lawId, "asOf", asOf);
        if (asOf.isBefore(HISTORY_START)) {
            return new Check("NOT_CHECKED", null, null);
        }

        Instant started = Instant.now();
        try {
            return transaction.execute(transactionStatus -> {
                StoredCheck previous = readCheck(params);
                Check cached = reuse(previous, started);
                if (cached != null) {
                    return cached;
                }

                // 동일 법령·기준일의 요청 중 한 건만 외부 API를 호출합니다.
                boolean acquired = Boolean.TRUE.equals(jdbc.queryForObject("""
                        select pg_try_advisory_xact_lock(hashtextextended(
                            'law-history-lookup:' || :lawId || ':' || cast(:asOf as text), 0))
                        """, params, Boolean.class));
                if (!acquired) {
                    return stale(previous);
                }

                Check justCompleted = reuse(readCheck(params), Instant.now());
                if (justCompleted != null) {
                    return justCompleted;
                }

                Instant deadline = started.plus(REQUEST_BUDGET);
                List<SourceVersion> sourceVersions = candidates(lawId, asOf, deadline);
                List<Long> versionIds = new ArrayList<>();
                for (SourceVersion candidate : sourceVersions) {
                    Map<String, Object> sourceKey = Map.of("lawId", lawId, "mst", candidate.mst(),
                            "effectiveOn", candidate.effectiveOn(), "status", candidate.status());
                    List<Long> stored = jdbc.queryForList("""
                            select id from law_history.version
                            where law_id = :lawId and mst = :mst and effective_on = :effectiveOn
                            """, sourceKey, Long.class);
                    long id;
                    if (stored.isEmpty()) {
                        String document = document(lawId, candidate, deadline);
                        id = jdbc.queryForObject(
                                "select law_history.store_document(cast(:document as jsonb))",
                                Map.of("document", document), Long.class);
                    } else {
                        id = stored.get(0);
                    }
                    jdbc.update("""
                            update law_history.version set status = :status
                            where id = :id and status is distinct from :status
                            """, Map.of("id", id, "status", candidate.status()));
                    versionIds.add(id);
                }
                Instant checkedAt = Instant.now();
                jdbc.update("""
                        insert into law_history.lookup_check (law_id, as_of, checked_at, attempted_at, version_ids)
                        values (:lawId, :asOf, :checkedAt, :checkedAt, cast(:versionIds as jsonb))
                        on conflict (law_id, as_of) do update
                        set checked_at = excluded.checked_at, attempted_at = excluded.attempted_at,
                            version_ids = excluded.version_ids
                        """, Map.of("lawId", lawId, "asOf", asOf, "checkedAt", checkedAt.atOffset(ZoneOffset.UTC),
                        "versionIds", json(versionIds)));
                return new Check("CHECKED", checkedAt, versionIds);
            });
        } catch (RuntimeException failure) {
            // 요청 URL과 인증값을 로그에 남기지 않습니다.
            log.warn("법령 연혁 확인 실패 lawId={} asOf={} type={}", lawId, asOf,
                    failure.getClass().getSimpleName());
            jdbc.update("""
                    insert into law_history.lookup_check (law_id, as_of, attempted_at)
                    values (:lawId, :asOf, :attemptedAt)
                    on conflict (law_id, as_of) do update
                    set attempted_at = greatest(law_history.lookup_check.attempted_at, excluded.attempted_at)
                    """, Map.of("lawId", lawId, "asOf", asOf, "attemptedAt", started.atOffset(ZoneOffset.UTC)));
            return stale(readCheck(params));
        }
    }

    private StoredCheck readCheck(Map<String, Object> params) {
        return jdbc.query("""
                select checked_at, attempted_at, version_ids::text as versions
                from law_history.lookup_check where law_id = :lawId and as_of = :asOf
                """, params, result -> {
            if (!result.next()) {
                return null;
            }
            OffsetDateTime checkedAt = result.getObject("checked_at", OffsetDateTime.class);
            String versions = result.getString("versions");
            List<Long> ids = versions == null ? null : nodes(parse(versions)).stream().map(JsonNode::longValue).toList();
            return new StoredCheck(checkedAt == null ? null : checkedAt.toInstant(),
                    result.getObject("attempted_at", OffsetDateTime.class).toInstant(), ids);
        });
    }

    private static Check reuse(StoredCheck previous, Instant now) {
        if (previous == null) {
            return null;
        }
        if (previous.checkedAt() != null && !previous.attemptedAt().isAfter(previous.checkedAt())
                && previous.checkedAt().plus(CACHE_TTL).isAfter(now)) {
            return new Check("CACHED", previous.checkedAt(), previous.versionIds());
        }
        return previous.attemptedAt().plus(RETRY_DELAY).isAfter(now) ? stale(previous) : null;
    }

    private static Check stale(StoredCheck previous) {
        return new Check("STALE", previous == null ? null : previous.checkedAt(),
                previous == null ? null : previous.versionIds());
    }

    private List<SourceVersion> candidates(String lawId, LocalDate asOf, Instant deadline) {
        LocalDate selectedDay = null;
        Map<String, SourceVersion> matching = new LinkedHashMap<>();
        for (int page = 1; ; page++) {
            JsonNode response = request("lawSearch.do", Map.of("target", "eflaw", "LID", lawId,
                    "nw", "1,2,3", "sort", "efdes", "display", "100", "page", String.valueOf(page)), deadline);
            JsonNode listing = response.path("LawSearch");
            String totalRows = required(listing, "totalCnt");
            List<JsonNode> rows = nodes(listing.path("law"));
            for (JsonNode row : rows) {
                if (!lawId.equals(paddedId(required(row, "법령ID")))) {
                    throw new IllegalStateException("법제처 목록의 법령 ID 불일치");
                }
                LocalDate effectiveOn = LocalDate.parse(required(row, "시행일자"), DAY);
                if (effectiveOn.isAfter(asOf)) {
                    continue;
                }
                if (selectedDay != null && effectiveOn.isBefore(selectedDay)) {
                    return matching.values().stream().sorted(Comparator.comparing(SourceVersion::mst)).toList();
                }
                if (selectedDay != null && effectiveOn.isAfter(selectedDay)) {
                    throw new IllegalStateException("법제처 목록의 시행일 순서 불일치");
                }
                selectedDay = effectiveOn;
                String mst = required(row, "법령일련번호");
                matching.putIfAbsent(mst, new SourceVersion(mst, effectiveOn, required(row, "현행연혁코드"),
                        LocalDate.parse(required(row, "공포일자"), DAY), required(row, "공포번호")));
            }
            int count = Integer.parseInt(totalRows);
            if (page * 100 >= count) {
                return matching.values().stream().sorted(Comparator.comparing(SourceVersion::mst)).toList();
            }
            if (rows.isEmpty()) {
                throw new IllegalStateException("법제처 목록 응답의 페이지 누락");
            }
        }
    }

    private String document(String lawId, SourceVersion source, Instant deadline) {
        JsonNode response = request("lawService.do", Map.of("target", "eflaw", "MST", source.mst(),
                "efYd", source.effectiveOn().format(DAY)), deadline).path("법령");
        JsonNode info = response.path("기본정보");
        String publicationNumber = required(info, "공포번호");
        if (!lawId.equals(paddedId(required(info, "법령ID")))
                || !source.effectiveOn().equals(LocalDate.parse(required(info, "시행일자"), DAY))
                || !source.publishedOn().equals(LocalDate.parse(required(info, "공포일자"), DAY))
                || Long.parseLong(source.publicationNumber()) != Long.parseLong(publicationNumber)) {
            throw new IllegalStateException("법제처 목록과 본문 판본 불일치");
        }
        List<Map<String, Object>> articles = new ArrayList<>();
        for (JsonNode unit : nodes(response.path("조문").path("조문단위"))) {
            ArticleTree tree = articleTree(unit, 0);
            String branch = unit.path("조문가지번호").asText("");
            String number = unit.path("조문번호").asText("") + (branch.isEmpty() || branch.equals("0") ? "" : "의" + branch);
            String title = unit.path("조문제목").asText("");
            articles.add(Map.of("hash", digest(tree.body()), "body", tree.body(), "text", tree.text(),
                    "title", "제" + number + "조" + (title.isEmpty() ? "" : " " + title), "metadata", tree.metadata()));
        }
        if (articles.stream().allMatch(article -> ((String) article.get("text")).isBlank())) {
            throw new IllegalStateException("법제처 본문 누락");
        }
        Map<String, Object> result = new LinkedHashMap<>(Map.of(
                "law_id", lawId, "mst", source.mst(), "effective_on", source.effectiveOn().toString(),
                "name", required(info, "법령명_한글"), "publication_on", source.publishedOn().toString(),
                "publication_number", publicationNumber, "articles", articles));
        result.put("document_hash", digest(result));
        result.put("status", source.status());
        return json(result);
    }

    private ArticleTree articleTree(JsonNode unit, int level) {
        List<String> fields = CONTENT_FIELDS.get(level);
        String textField = fields.get(fields.size() - 1);
        String childField = level < CHILD_FIELDS.size() ? CHILD_FIELDS.get(level) : null;
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> metadata = new LinkedHashMap<>();
        unit.properties().forEach(entry -> {
            if (fields.contains(entry.getKey())) {
                if (!entry.getValue().isNull()) {
                    body.put(entry.getKey(), mapper.convertValue(entry.getValue(), Object.class));
                }
            } else if (!Objects.equals(entry.getKey(), childField)) {
                metadata.put(entry.getKey(), mapper.convertValue(entry.getValue(), Object.class));
            }
        });

        List<String> lines = new ArrayList<>();
        if (body.containsKey(textField)) {
            readLines(unit.path(textField), lines);
            if (!lines.isEmpty()) {
                body.put(textField, String.join("\n", lines));
            }
        }
        if (childField != null) {
            List<ArticleTree> children = nodes(unit.path(childField)).stream()
                    .map(child -> articleTree(child, level + 1)).toList();
            if (!children.isEmpty()) {
                body.put(childField, children.stream().map(ArticleTree::body).toList());
                if (children.stream().anyMatch(child -> !child.metadata().isEmpty())) {
                    metadata.put(childField, children.stream().map(ArticleTree::metadata).toList());
                }
                children.stream().map(ArticleTree::text).filter(text -> !text.isEmpty()).forEach(lines::add);
            }
        }
        return new ArticleTree(body, metadata, String.join("\n", lines));
    }

    private JsonNode request(String route, Map<String, String> arguments, Instant deadline) {
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (credential == null || credential.isBlank() || remaining.isZero() || remaining.isNegative()) {
            throw new IllegalStateException("법제처 인증 설정 또는 요청 시간 확인 필요");
        }
        UriComponentsBuilder url = UriComponentsBuilder.fromUri(API.resolve(route))
                .queryParam("OC", credential).queryParam("type", "JSON");
        arguments.forEach(url::queryParam);
        try {
            HttpRequest request = HttpRequest.newBuilder(url.build().encode().toUri()).timeout(remaining).GET().build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IllegalStateException("법제처 HTTP 응답 오류");
            }
            return parse(response.body());
        } catch (IOException failure) {
            throw new IllegalStateException("법제처 연결 실패", failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("법제처 요청 중단", failure);
        }
    }

    private static String paddedId(String lawId) {
        return "0".repeat(Math.max(0, 6 - lawId.length())) + lawId;
    }

    private static List<JsonNode> nodes(JsonNode value) {
        if (value.isMissingNode() || value.isNull() || value.isTextual() && value.asText().isEmpty()) {
            return List.of();
        }
        if (value.isObject()) {
            return List.of(value);
        }
        if (!value.isArray()) {
            throw new IllegalStateException("법제처 응답의 목록 형태 불일치");
        }
        List<JsonNode> values = new ArrayList<>();
        value.forEach(values::add);
        return values;
    }

    private static void readLines(JsonNode value, List<String> lines) {
        if (value.isTextual()) {
            lines.add(value.asText());
        } else if (value.isArray()) {
            value.forEach(item -> readLines(item, lines));
        } else {
            throw new IllegalStateException("법제처 응답의 조문 내용 형태 불일치");
        }
    }

    private static String required(JsonNode node, String field) {
        String value = node.path(field).asText("");
        if (value.isBlank()) {
            throw new IllegalStateException("법제처 응답의 필수 필드 누락");
        }
        return value;
    }

    private JsonNode parse(String text) {
        try {
            return mapper.readTree(text);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("법제처 JSON 응답 해석 실패", failure);
        }
    }

    private String json(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("법령 JSON 생성 실패", failure);
        }
    }

    private String digest(Object value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(json(value).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
