package lawpal.lawpal.domain.chunk.controller;

import lawpal.lawpal.common.response.ApiResponse;
import lawpal.lawpal.common.response.ApiResponseEnum;
import lawpal.lawpal.domain.law.service.LawHistorySyncService;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
public class LawHistoryController {

    private final NamedParameterJdbcTemplate jdbc;
    private final LawHistorySyncService syncService;

    public LawHistoryController(NamedParameterJdbcTemplate jdbc, LawHistorySyncService syncService) {
        this.jdbc = jdbc;
        this.syncService = syncService;
    }

    @GetMapping(value = "/api/v1/chunks/law-history")
    public ResponseEntity<?> getLawHistory(
            @RequestParam String lawId,
            @RequestParam LocalDate asOf,
            @RequestParam(required = false) String mst,
            @RequestParam(required = false) String query,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size
    ) {
        if (!lawId.matches("[0-9]{6}") || (mst != null && !mst.matches("[0-9]+"))
                || page < 1 || size < 1 || size > 100) {
            return ResponseEntity.badRequest().body(Map.of("message", "법령 ID, 일련번호 또는 페이지 범위를 확인하세요."));
        }

        LawHistorySyncService.Check check = syncService.synchronize(lawId, asOf);
        Map<String, Object> sync = new HashMap<>();
        sync.put("status", check.state());
        sync.put("lastCheckedAt", check.lastCheckedAt() == null ? null : check.lastCheckedAt().toString());

        Map<String, Object> parameters = new HashMap<>();
        parameters.put("lawId", lawId);
        parameters.put("asOf", asOf);
        List<Map<String, Object>> versions = List.of();
        List<Long> checkedIds = check.versionIds();
        if (checkedIds == null || !checkedIds.isEmpty()) {
            String filterVersion = """
                    and v.effective_on = (
                        select max(candidate.effective_on) from law_history.version candidate
                        where candidate.law_id = :lawId and candidate.effective_on <= :asOf
                    )
                    and exists (
                        select 1 from law_history.coverage c
                        where c.law_id = :lawId and :asOf between c.starts_on and c.ends_on
                    )
                    """;
            if (checkedIds != null) {
                parameters.put("checkedIds", checkedIds);
                filterVersion = " and v.id in (:checkedIds) ";
            }
            versions = jdbc.queryForList("""
                    select v.id, v.mst, cast(v.effective_on as text) as effective_on, v.name, v.status,
                           cast(v.publication_on as text) as publication_on, v.publication_number
                    from law_history.version v
                    where v.law_id = :lawId
                    """ + filterVersion + " order by v.publication_on desc nulls last, v.id desc", parameters);
        }

        if (mst != null) {
            versions = versions.stream().filter(row -> mst.equals(row.get("mst"))).toList();
        }
        if (versions.isEmpty()) {
            boolean unavailable = checkedIds == null && "STALE".equals(check.state());
            return ResponseEntity.status(unavailable ? 503 : 404).body(Map.of(
                    "message", unavailable ? "법제처에서 확인하지 못했고 저장된 판본을 찾을 수 없습니다."
                            : "기준일에 대해 검증된 법령 판본이 없습니다.",
                    "sync", sync));
        }

        Map<String, Object> version = new HashMap<>(versions.get(0));
        // 같은 시행일의 원문이 다르면 호출자가 공개 판본 번호를 지정해야 합니다.
        if (versions.size() > 1) {
            List<Object> candidates = versions.stream().map(row -> row.get("mst")).toList();
            List<Boolean> equal = jdbc.queryForList("""
                    select count(distinct array(
                        select va.article_id from law_history.version_article va
                        where va.version_id = v.id order by va.position
                    )) = 1
                    from law_history.version v
                    where v.id in (:candidateIds)
                    """, Map.of("candidateIds", versions.stream().map(row -> row.get("id")).toList()), Boolean.class);
            if (!Boolean.TRUE.equals(equal.get(0))) {
                return ResponseEntity.status(409).body(Map.of(
                        "message", "같은 시행일에 내용이 다른 판본이 있습니다. mst를 지정하세요.",
                        "candidateMsts", candidates, "sync", sync));
            }
        }
        version.put("scheduled", LocalDate.parse((String) version.get("effective_on"))
                .isAfter(LocalDate.now(ZoneId.of("Asia/Seoul"))));
        parameters.put("versionId", version.remove("id"));
        String filter = "";
        if (query != null && !query.isBlank()) {
            String literal = query.strip().replace("!", "!!").replace("%", "!%").replace("_", "!_");
            parameters.put("term", "%" + literal + "%");
            filter = " and (a.title like :term escape '!' or a.search_text like :term escape '!')";
        }
        String from = """
                from law_history.version_article va
                join law_history.article a on a.id = va.article_id
                where va.version_id = :versionId
                  and (a.body->>'조문여부' = '조문' or (
                      a.body->>'조문여부' = '전문' and not exists (
                          select 1 from law_history.version_article numbered
                          join law_history.article entry on entry.id = numbered.article_id
                          where numbered.version_id = va.version_id and entry.body->>'조문여부' = '조문'
                      )
                  ))
                """ + filter;
        long total = jdbc.queryForObject("select count(*) " + from, parameters, Long.class);
        parameters.put("offset", (long) (page - 1) * size);
        parameters.put("limit", size);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                select a.id, case when a.body->>'조문여부' = '전문' then '전문' else a.title end as title,
                       a.search_text as content, a.body->>'조문여부' as article_type,
                       a.body->>'조문번호' as article_number,
                       a.body->>'조문가지번호' as article_branch_number,
                       va.source_metadata->>'조문키' as source_key,
                       va.source_metadata->>'조문시행일자' as article_effective_on,
                       va.position
                """ + from + " order by va.position limit :limit offset :offset", parameters);

        return ResponseEntity.ok(ApiResponse.successWithData(
                Map.of("lawId", lawId, "asOf", asOf.toString(), "version", version, "list", rows, "sync", sync,
                        "currentPage", page, "totalPages", (total + size - 1) / size, "totalElements", total),
                ApiResponseEnum.GET_SUCCESS));
    }
}
