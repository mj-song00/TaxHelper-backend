package lawpal.lawpal.common.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lawpal.lawpal.common.exception.BaseException;
import lawpal.lawpal.common.exception.ExceptionEnum;
import lawpal.lawpal.domain.cases.dto.request.PrecSummaryRequest;
import lawpal.lawpal.domain.cases.dto.request.PrecedentDetailRequest;
import lawpal.lawpal.domain.cases.dto.request.PrecedentListRequest;
import lawpal.lawpal.domain.cases.dto.request.PrecedentRequest;
import lawpal.lawpal.domain.law.dto.request.LawDetailRequest;
import lawpal.lawpal.domain.law.dto.request.LawListRequest;
import lawpal.lawpal.domain.law.dto.request.LawRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Component
@RequiredArgsConstructor
@Slf4j
public class LawApiClient {

    private static final Pattern DECISION_TEXT = Pattern.compile(
            "주\\s*문|이\\s*유|판\\s*결|결\\s*정|기\\s*각|각\\s*하|당사자|청\\s*구|사\\s*건");

    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    @Value("${api.url}")
    private String apiUrl;

    @Value("${api.detail}")
    private String detailUrl;


    public LawListRequest fetchLawList(String keyword, int page, int numOfRows) {
        String url = apiUrl
                + "&target=eflaw"
                + "&query=" + keyword
                + "&type=JSON"
                + "&page=" + page
                + "&display=" + numOfRows;

        try {
            String response = restClient.get()
                    .uri(url)
                    .retrieve()
                    .body(String.class);

            log.info("법령 API 응답 성공");

            return objectMapper.readValue(response, LawListRequest.class);

        } catch (RestClientException e) {
            log.error("법령 API 호출 실패");
            log.error("요청 URL = {}", url);
            log.error("에러 메시지 = {}", e.getMessage(), e);

            throw new BaseException(ExceptionEnum.API_CALL_FAILED);
        } catch (Exception e) {

            log.error("법령 API JSON 매핑 실패");
            log.error("응답 매핑 중 예외 발생", e);

            throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
        }
    }

    public  LawDetailRequest fetchLawDetail(String lawId) {
        String url =  detailUrl
                + "&target=eflaw"
                + "&ID=" + lawId
                + "&type=JSON";

        try {
            String response = restClient.get()
                    .uri(url)
                    .retrieve()
                    .body(String.class);

            /**
             * JsonNode : 잭은에서 제공하는 json 트리 구조 객체
             */
            JsonNode root = objectMapper.readTree(response);
            JsonNode lawNode = root.get("법령");

            if (lawNode == null) {
                log.warn("법령 node 없음. lawId = {}", lawId);
                return null;
            }

            if (lawNode.isTextual()) {
                log.warn("법령 상세 없음. lawId = {}, message = {}", lawId, lawNode.asText());
                return null;
            }

            log.info("법령 API 응답 성공");

            LawRequest lawRequest = objectMapper.readValue(response, LawRequest.class);

            return lawRequest.get법령();

        } catch (RestClientException e) {
            log.error("법령 API 호출 실패");
            log.error("요청 URL = {}", url);
            log.error("에러 메시지 = {}", e.getMessage(), e);

            throw new BaseException(ExceptionEnum.API_CALL_FAILED);
        } catch (Exception e) {
            log.error("법령 API JSON 매핑 실패");
            log.error("응답 매핑 중 예외 발생", e);

            throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
        }
    }

    public PrecedentListRequest fetchPreList(String keyword, int page, String source) {
        String url = apiUrl
                + "&target=prec"
                + (keyword == null ? "" : "&query=" + keyword)
                + "&type=JSON"
                + "&page=" + page
                + (source == null ? "" : "&datSrcNm=" + source + "&display=100");

        try {
            String response = restClient.get()
                    .uri(url)
                    .retrieve()
                    .body(String.class);

            return objectMapper.readValue(response, PrecedentListRequest.class);

        } catch (RestClientException e) {
            log.warn("판례 목록 API 호출 실패 page = {}, type = {}", page, e.getClass().getSimpleName());

            throw new BaseException(ExceptionEnum.API_CALL_FAILED);
        } catch (Exception e) {

            log.warn("판례 목록 JSON 매핑 실패 page = {}, type = {}", page, e.getClass().getSimpleName());

            throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
        }
    }

    public PrecedentRequest fetchPrecDetail(String precedentSerialNumber, PrecSummaryRequest nationalTaxCase) {
        if (nationalTaxCase != null) {
            if (!precedentSerialNumber.matches("[0-9]+")
                    || !"국세법령정보시스템".equals(nationalTaxCase.getDataSourceName())) {
                throw new BaseException(ExceptionEnum.INVALID_INPUT_VALUE);
            }
            try {
                // 법제처 HTML 상세가 가리키는 판례 팝업에서 국세청 문서 ID를 확인한다.
                Connection.Response link = Jsoup.connect("https://www.law.go.kr/LSW/precInfoP.do")
                        .data("precSeq", precedentSerialNumber).data("mode", "0")
                        .followRedirects(false).timeout(15_000).execute();
                String location = link.header("Location");
                if (link.statusCode() != 302 || location == null) {
                    log.warn("국세청 판례 원문 링크 없음 serial = {}, status = {}", precedentSerialNumber, link.statusCode());
                    throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                }

                URI viewer = URI.create(location);
                if (!"https".equals(viewer.getScheme()) || !"taxlaw.nts.go.kr".equals(viewer.getHost())
                        || !"/qt/USEQTA002P.do".equals(viewer.getPath())
                        || viewer.getRawQuery() == null || !viewer.getRawQuery().matches("ntstDcmId=[0-9]+")) {
                    log.warn("국세청 판례 상세 링크 형식 불일치 serial = {}", precedentSerialNumber);
                    throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                }
                String documentId = viewer.getRawQuery().substring("ntstDcmId=".length());

                // 공개 상세 화면이 판결내용 영역에 표시할 HTML 첨부를 읽는 요청이다.
                String payload = objectMapper.writeValueAsString(Map.of("dcmDVO", Map.of("ntstDcmId", documentId)));
                Connection.Response response = Jsoup.connect("https://taxlaw.nts.go.kr/action.do")
                        .header("Origin", "https://taxlaw.nts.go.kr")
                        .header("X-Requested-With", "XMLHttpRequest")
                        .referrer(viewer.toString())
                        .data("actionId", "ASIQTB002PR01").data("paramData", payload)
                        .method(Connection.Method.POST).followRedirects(false)
                        .ignoreContentType(true).timeout(25_000).maxBodySize(25_000_000).execute();
                JsonNode result = objectMapper.readTree(response.body());
                JsonNode detail = result.path("data").path("ASIQTB002PR01");
                JsonNode metadata = detail.path("dcmDVO");
                String expectedCase = nationalTaxCase.getCaseNumber().replaceAll("[^0-9가-힣]", "");
                String reportedCase = metadata.path("ntstDcmDscmCntn").asText().replaceAll("[^0-9가-힣]", "");
                String courtCaseNumber = metadata.path("dsbdHpnnNo").asText("");
                String courtCase = courtCaseNumber.replaceAll("[^0-9가-힣]", "");
                if (response.statusCode() != 200 || !"SUCCESS".equals(result.path("status").asText())
                        || !documentId.equals(metadata.path("ntstDcmId").asText())
                        || expectedCase.isBlank()
                        || !(expectedCase.equals(reportedCase) || expectedCase.equals(courtCase))) {
                    log.warn("국세청 판례 문서 식별 불일치 serial = {}, responseStatus = {}, hasDocument = {}",
                            precedentSerialNumber, response.statusCode(), metadata.hasNonNull("ntstDcmId"));
                    throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                }

                Set<String> sections = new LinkedHashSet<>();
                for (JsonNode attachment : detail.path("dcmHwpEditorDVOList")) {
                    if (!"html".equalsIgnoreCase(attachment.path("dcmFleTy").asText())) {
                        continue;
                    }
                    var document = Jsoup.parse(attachment.path("dcmFleByte").asText());
                    document.select("script, style, nav, footer, button, input, form, iframe, [hidden]").remove();
                    String content = document.body().text();
                    if (content.length() >= 30
                            && !content.equals("상세내용이 없습니다.")
                            && DECISION_TEXT.matcher(content).find()) {
                        sections.add(content);
                    }
                }
                if (sections.isEmpty()) {
                    log.warn("국세청 판례 전문 확인 실패 serial = {}, attachments = {}",
                            precedentSerialNumber, detail.path("dcmHwpEditorDVOList").size());
                    throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                }
                String summary = Jsoup.parse(metadata.path("ntstDcmGistCntn").asText("")).text();
                PrecedentDetailRequest parsed = new PrecedentDetailRequest(
                        precedentSerialNumber, courtCaseNumber.isBlank() ? nationalTaxCase.getCaseNumber() : courtCaseNumber,
                        nationalTaxCase.getCaseName(),
                        nationalTaxCase.getCourtName(), nationalTaxCase.getSentencingDate(),
                        null, null, summary.isBlank() ? null : summary, String.join("\n\n", sections), null);
                return new PrecedentRequest(parsed);
            } catch (IOException | IllegalArgumentException e) {
                log.warn("국세청 판례 상세 조회 실패 precedentSerialNumber = {}, type = {}",
                        precedentSerialNumber, e.getClass().getSimpleName());
                throw new BaseException(ExceptionEnum.API_CALL_FAILED);
            }
        }


        String url =  detailUrl
                + "&target=prec"
                + "&ID=" + precedentSerialNumber
                + "&type=JSON";

        try {
            String response = restClient.get()
                    .uri(url)
                    .retrieve()
                    .body(String.class);

            return objectMapper.readValue(response, PrecedentRequest.class);

        } catch (RestClientException e) {
            log.warn("판례 상세 API 호출 실패 precedentSerialNumber = {}, type = {}",
                    precedentSerialNumber, e.getClass().getSimpleName());

            throw new BaseException(ExceptionEnum.API_CALL_FAILED);
        } catch (Exception e) {

            log.warn("판례 상세 JSON 매핑 실패 precedentSerialNumber = {}, type = {}",
                    precedentSerialNumber, e.getClass().getSimpleName());

            throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
        }
    }
}
