package lawpal.lawpal.domain.cases.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import lawpal.lawpal.common.config.LawApiClient;
import lawpal.lawpal.common.exception.BaseException;
import lawpal.lawpal.common.exception.ExceptionEnum;
import lawpal.lawpal.domain.cases.dto.request.*;
import lawpal.lawpal.domain.cases.entity.Case;
import lawpal.lawpal.domain.cases.repository.CaseRepository;
import lawpal.lawpal.domain.precedent.entity.Precedent;
import lawpal.lawpal.domain.precedent.enums.PrecedentStatus;
import lawpal.lawpal.domain.precedent.repository.PrecedentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Service
@Slf4j
@RequiredArgsConstructor
@Transactional
public class CaseService {

    private final CaseRepository caseRepository;
    private final PrecedentRepository precedentRepository;
    private final LawApiClient lawApiClient;
    private final PlatformTransactionManager transactionManager;

    @PersistenceContext
    private EntityManager entityManager;

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int requestData(String query, List<PrecSummaryRequest> nationalTaxCases) {
        boolean nationalTax = nationalTaxCases != null;
        TransactionTemplate rowTransaction = new TransactionTemplate(transactionManager);
        rowTransaction.setPropagationBehavior(nationalTax
                ? TransactionDefinition.PROPAGATION_REQUIRES_NEW : TransactionDefinition.PROPAGATION_REQUIRED);
        TransactionTemplate serialLookup = new TransactionTemplate(transactionManager);
        serialLookup.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        serialLookup.setReadOnly(true);
        Supplier<Integer> collect = () -> {
            Pattern docket = Pattern.compile("^([^0-9]+?)[\\s-]*(\\d{2,4})[\\s-]*([가-힣]+)[\\s-]*(\\d+).*$");
            int page = 1;
            int total = 0;
            int skipped = 0;
            int saved = 0;
            int failed = 0;

            while (true) {
                List<PrecSummaryRequest> list = nationalTaxCases;
                if (!nationalTax) {
                    PrecedentListRequest response = lawApiClient.fetchPreList(query, page, null);
                    if (response == null || response.getPreSearch() == null) {
                        throw new BaseException(ExceptionEnum.API_CALL_FAILED);
                    }
                    list = response.getPreSearch().getPrec();
                }
                if (list == null || list.isEmpty()) {
                    break;
                }

                for (PrecSummaryRequest item : list) {
                    total++;
                    String serial = item.getPrecedentSerialNumber();
                    if (!(nationalTax ? "국세법령정보시스템" : "대법원").equals(item.getDataSourceName())) {
                        skipped++;
                        continue;
                    }

                    try {
                        boolean recorded = nationalTax
                                ? Boolean.TRUE.equals(serialLookup.execute(status ->
                                        precedentRepository.existsByPrecedentSerialNumber(serial)))
                                : precedentRepository.existsByPrecedentSerialNumber(serial);
                        if (recorded) {
                            skipped++;
                            continue;
                        }
                        String caseNumber = item.getCaseNumber();
                        String courtName = item.getCourtName();
                        String courtTypeCode = item.getCourtTypeCode();
                        PrecedentDetailRequest detail = null;
                        if (nationalTax) {
                            if (!StringUtils.hasText(caseNumber) || !StringUtils.hasText(item.getSentencingDate())
                                    || !StringUtils.hasText(item.getCaseCode()) || !StringUtils.hasText(item.getCaseTypeName())) {
                                throw new BaseException(ExceptionEnum.INVALID_INPUT_VALUE);
                            }
                            detail = lawApiClient.fetchPrecDetail(serial, item).getPrecService();
                            if (detail == null || !StringUtils.hasText(detail.get판례내용())) {
                                throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                            }
                            var components = docket.matcher(caseNumber.strip());
                            if (!components.matches()) {
                                components = docket.matcher(detail.getCaseNumber().strip());
                            }
                            if (components.matches()) {
                                caseNumber = components.group(2) + components.group(3) + components.group(4);
                                if (!StringUtils.hasText(courtName)) {
                                    courtName = components.group(1).strip();
                                }
                            }
                            if (!StringUtils.hasText(courtName)) {
                                log.warn("국세청 판례 법원명 확인 실패 serial = {}", serial);
                                throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                            }
                            if (!StringUtils.hasText(courtTypeCode)) {
                                courtTypeCode = "대법원".equals(courtName) ? "400201" : "400202";
                            }
                        }

                        String savedCaseNumber = caseNumber;
                        String savedCourtName = courtName;
                        String savedCourtTypeCode = courtTypeCode;
                        PrecedentDetailRequest verified = detail;
                        boolean written = Boolean.TRUE.equals(rowTransaction.execute(status -> {
                            if (nationalTax) {
                                String courtKey = savedCourtName.replace("고등법원", "고법")
                                        .replace("지방법원", "지법").replace("행정법원", "행법").replace(" ", "");
                                String dateKey = item.getSentencingDate().replaceAll("[^0-9]", "");
                                entityManager.createNativeQuery("select 1 from pg_advisory_xact_lock(hashtextextended(:caseKey,0))")
                                        .setParameter("caseKey", courtKey + "|" + savedCaseNumber + "|" + dateKey)
                                        .getSingleResult();
                                boolean duplicateCase = (Boolean) entityManager.createNativeQuery("""
                                        select exists (
                                            select 1 from cases c
                                            where c.case_number in (:number, :sourceNumber)
                                              and regexp_replace(c.sentencing_date, '[^0-9]', '', 'g') = :dateKey
                                              and ((:prefixedNumber and c.case_number = :sourceNumber)
                                                   or replace(replace(replace(replace(c.court_name, '고등법원', '고법'),
                                                        '지방법원', '지법'), '행정법원', '행법'), ' ', '') = :courtKey)
                                        )
                                        """).setParameter("number", savedCaseNumber)
                                        .setParameter("sourceNumber", item.getCaseNumber())
                                        .setParameter("prefixedNumber", !savedCaseNumber.equals(item.getCaseNumber()))
                                        .setParameter("dateKey", dateKey).setParameter("courtKey", courtKey)
                                        .getSingleResult();
                                if (duplicateCase) {
                                    return false;
                                }
                            }
                            if (precedentRepository.existsByPrecedentSerialNumber(serial)) {
                                return false;
                            }

                            Case caseEntity = Case.builder()
                                    .caseNumber(savedCaseNumber)
                                    .caseCode(item.getCaseCode())
                                    .caseTypeName(item.getCaseTypeName())
                                    .sentence(item.getSentence())
                                    .sentencingDate(item.getSentencingDate())
                                    .courtTypeCode(savedCourtTypeCode)
                                    .courtName(savedCourtName)
                                    .caseName(item.getCaseName())
                                    .build();
                            caseRepository.save(caseEntity);

                            Precedent precedent = Precedent.builder()
                                    .precedentSerialNumber(serial)
                                    .judgmentType(item.getJudgmentType())
                                    .caseType(item.getCaseTypeName())
                                    .cases(caseEntity)
                                    .build();
                            if (verified != null) {
                                precedent.updateDetail(verified.get판례내용(), verified.get판시사항(),
                                        verified.get참조조문(), verified.get참조판례(), verified.get판결요지());
                                precedent.updateStatus(PrecedentStatus.DETAIL_SAVED);
                            }
                            precedentRepository.save(precedent);
                            return true;
                        }));
                        if (written) {
                            saved++;
                            if (nationalTax) {
                                log.info("국세청 판례 커밋 완료 serial = {}", serial);
                            }
                        } else {
                            skipped++;
                            if (nationalTax) {
                                log.info("국세청 판례 중복 제외 serial = {}", serial);
                            }
                        }
                    } catch (RuntimeException failure) {
                        if (!nationalTax) {
                            throw failure;
                        }
                        failed++;
                        String code = failure instanceof BaseException apiFailure
                                ? apiFailure.getExceptionEnum().name() : failure.getClass().getSimpleName();
                        log.warn("국세청 판례 처리 실패 serial = {}, code = {}", serial, code);
                    }
                }
                if (nationalTax) {
                    break;
                }
                page++;
            }
            log.info("판례 수집 완료 total = {}, saved = {}, skipped = {}, failed = {}", total, saved, skipped, failed);
            return failed;
        };
        return nationalTax ? collect.get() : rowTransaction.execute(status -> collect.get());
    }

    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public int savePreDetail(List<Long> precedentIds, boolean jsonOnly) {
        List<Precedent> precedents = precedentIds == null
                ? precedentRepository.findAll()
                : precedentRepository.findAllById(precedentIds);
        TransactionTemplate detailTransaction = new TransactionTemplate(transactionManager);
        detailTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        int successCount = 0;
        int notFoundCount = 0;
        int failCount = 0;

        for (Precedent item : precedents) {
            if (StringUtils.hasText(item.getFullText())) {
                continue;
            }

            try {
                String fullText = null;
                String issue = null;
                String referenceArticles = null;
                String referenceCases = null;
                String judgmentSummary = null;

                /*
                 * 1. 기존 JSON 상세 조회
                 */
                PrecedentRequest detail =
                        lawApiClient.fetchPrecDetail(item.getPrecedentSerialNumber(), null);

                PrecedentDetailRequest precService = detail == null ? null : detail.getPrecService();
                if (precService != null) {
                    fullText = precService.get판례내용();
                    issue = precService.get판시사항();
                    referenceArticles = precService.get참조조문();
                    referenceCases = precService.get참조판례();
                    judgmentSummary = precService.get판결요지();
                }

                /*
                 * JSON 응답이 없거나 판례 본문이 없다면
                 * 국세법령정보시스템 HTML 상세 조회
                 */
                if (!jsonOnly && !StringUtils.hasText(fullText)) {
                    String detailUrl =
                            "https://www.law.go.kr/LSW/precInfoP.do"
                                    + "?precSeq="
                                    + item.getPrecedentSerialNumber()
                                    + "&mode=0";

                    log.info("HTML 판례 상세 조회 시작 id = {}, url = {}",
                            item.getId(),
                            detailUrl);

                    Document document = Jsoup.connect(detailUrl)
                            .userAgent(
                                    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) "
                                            + "AppleWebKit/537.36 "
                                            + "(KHTML, like Gecko) "
                                            + "Chrome/149.0.0.0 Safari/537.36"
                            )
                            .referrer("https://www.law.go.kr/")
                            .timeout(150_000)
                            .get();

                    /*
                     * 불필요한 화면 요소 제거
                     */
                    document.select(
                            "script, style, iframe, nav, header, footer, "
                                    + "button, input, form, noscript"
                    ).remove();

                    /*
                     * 테이블 형태 데이터 파싱
                     *
                     * 예:
                     * <tr>
                     *     <th>판시사항</th>
                     *     <td>내용</td>
                     * </tr>
                     */
                    for (Element row : document.select("tr")) {
                        Elements children = row.children();

                        if (children.size() < 2) {
                            continue;
                        }

                        String label = children.get(0)
                                .text()
                                .replaceAll("\\s+", "")
                                .replace("：", ":")
                                .replace(":", "");

                        String value = children.get(1).text().trim();

                        if (value.isBlank()) {
                            continue;
                        }

                        if ("판시사항".equals(label)) {
                            issue = value;
                        } else if ("판결요지".equals(label)) {
                            judgmentSummary = value;
                        } else if ("참조조문".equals(label)) {
                            referenceArticles = value;
                        } else if ("참조판례".equals(label)) {
                            referenceCases = value;
                        } else if ("판례내용".equals(label)
                                || "판결내용".equals(label)
                                || "전문".equals(label)
                                || "판결문".equals(label)) {
                            fullText = value;
                        }
                    }

                    /*
                     * dt/dd 형태 데이터 파싱
                     *
                     * 예:
                     * <dt>판시사항</dt>
                     * <dd>내용</dd>
                     */
                    for (Element dt : document.select("dt")) {
                        Element dd = dt.nextElementSibling();

                        if (dd == null || !"dd".equalsIgnoreCase(dd.tagName())) {
                            continue;
                        }

                        String label = dt.text()
                                .replaceAll("\\s+", "")
                                .replace("：", ":")
                                .replace(":", "");

                        String value = dd.text().trim();

                        if (value.isBlank()) {
                            continue;
                        }

                        if ("판시사항".equals(label)) {
                            issue = value;
                        } else if ("판결요지".equals(label)) {
                            judgmentSummary = value;
                        } else if ("참조조문".equals(label)) {
                            referenceArticles = value;
                        } else if ("참조판례".equals(label)) {
                            referenceCases = value;
                        } else if ("판례내용".equals(label)
                                || "판결내용".equals(label)
                                || "전문".equals(label)
                                || "판결문".equals(label)) {
                            fullText = value;
                        }
                    }

                    /*
                     * 표 구조에서 판례 전문을 찾지 못한 경우
                     * 본문 영역 후보를 확인
                     */
                    if (fullText == null || fullText.isBlank()) {
                        Elements contentElements = document.select(
                                "#contentBody, "
                                        + "#content, "
                                        + "#bodyContent, "
                                        + ".contentBody, "
                                        + ".content, "
                                        + ".conBox, "
                                        + ".lawcon, "
                                        + ".lawContent, "
                                        + ".precContent"
                        );

                        String contentText = contentElements.text().trim();

                        if (!contentText.isBlank()) {
                            fullText = contentText;
                        }
                    }

                    /*
                     * 사이트의 HTML 구조를 아직 정확히 특정하지 못한 경우를 위한
                     * 마지막 fallback
                     */
                    if (fullText == null || fullText.isBlank()) {
                        String bodyText = document.body() == null
                                ? null
                                : document.body().text().trim();

                        if (bodyText != null
                                && !bodyText.isBlank()
                                && !bodyText.contains("요청하신 판례가 존재하지 않습니다")) {
                            fullText = bodyText;
                        }
                    }

                    log.info("HTML 판례 상세 조회 완료 id = {}, precedentSerialNumber = {}",
                            item.getId(),
                            item.getPrecedentSerialNumber());
                }

                if (!StringUtils.hasText(fullText)) {
                    notFoundCount++;
                    log.warn("판례 전문 없음 precedentSerialNumber = {}", item.getPrecedentSerialNumber());
                    continue;
                }

                String resolvedText = fullText;
                String resolvedIssue = issue;
                String resolvedArticles = referenceArticles;
                String resolvedCases = referenceCases;
                String resolvedSummary = judgmentSummary;
                boolean saved = Boolean.TRUE.equals(detailTransaction.execute(status -> {
                    Precedent current = entityManager.find(
                            Precedent.class, item.getId(), LockModeType.PESSIMISTIC_WRITE);
                    if (current == null || !item.getPrecedentSerialNumber().equals(current.getPrecedentSerialNumber())) {
                        throw new BaseException(ExceptionEnum.DATA_INTEGRITY_VIOLATION);
                    }
                    if (StringUtils.hasText(current.getFullText())) {
                        return false;
                    }
                    if (jsonOnly) {
                        if (precService == null
                                || !current.getPrecedentSerialNumber().equals(precService.getSerialNumber())
                                || !StringUtils.hasText(precService.getCaseNumber())) {
                            throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                        }
                        Case storedCase = current.getCases();
                        String listedCase = storedCase.getCaseNumber().strip().replaceFirst("^>\\s*", "");
                        // 상세 응답에는 법원 소재지 표기와 병합 사건번호가 함께 올 수 있다.
                        boolean match = listedCase.equals(precService.getCaseNumber().strip())
                                || Arrays.stream(precService.getCaseNumber().split(","))
                                .map(number -> number.strip()
                                        .replaceFirst("^\\([가-힣]{1,10}\\)\\s*", "")
                                        .replaceFirst("\\s*\\((병합|본소|반소|본심판|반심판|병합심판)\\)$", "")
                                        .replaceFirst("\\s*[~∼]\\s*[0-9]+$", ""))
                                .anyMatch(listedCase::equals);
                        // 목록 표시 번호가 상세 번호와 다른 경우에도 동일 일련번호·사건명·법원·선고일을 요구한다.
                        boolean matchingMetadata = StringUtils.hasText(storedCase.getCaseName())
                                && storedCase.getCaseName().strip().equals(precService.getCaseName())
                                && StringUtils.hasText(storedCase.getCourtName())
                                && storedCase.getCourtName().strip().equals(precService.getCourtName())
                                && StringUtils.hasText(storedCase.getSentencingDate())
                                && storedCase.getSentencingDate().replace(".", "").equals(precService.getDecisionDate());
                        if (!match && !matchingMetadata) {
                            log.warn("판례 사건번호 불일치 precedentSerialNumber = {}", item.getPrecedentSerialNumber());
                            throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                        }
                    }

                    current.updateDetail(
                            resolvedText,
                            StringUtils.hasText(current.getIssue()) ? current.getIssue() : resolvedIssue,
                            StringUtils.hasText(current.getReferenceArticles()) ? current.getReferenceArticles() : resolvedArticles,
                            StringUtils.hasText(current.getReferenceCases()) ? current.getReferenceCases() : resolvedCases,
                            StringUtils.hasText(current.getJudgmentSummary()) ? current.getJudgmentSummary() : resolvedSummary
                    );
                    current.updateStatus(PrecedentStatus.DETAIL_SAVED);
                    return true;
                }));
                if (saved) {
                    successCount++;
                    log.info("판례 상세 커밋 완료 precedentSerialNumber = {}", item.getPrecedentSerialNumber());
                }
            } catch (BaseException e) {
                failCount++;
                log.warn("판례 상세 처리 실패 precedentSerialNumber = {}, code = {}",
                        item.getPrecedentSerialNumber(), e.getExceptionEnum().name());
            } catch (IOException | RuntimeException e) {
                failCount++;
                log.error("판례 상세 저장 실패 precedentSerialNumber = {}, type = {}",
                        item.getPrecedentSerialNumber(), e.getClass().getSimpleName());
            }
        }

        log.info(
                "판례 상세 저장 완료 total = {}, success = {}, notFound = {}, fail = {}",
                precedents.size(),
                successCount,
                notFoundCount,
                failCount
        );
        return notFoundCount + failCount;
    }
}


