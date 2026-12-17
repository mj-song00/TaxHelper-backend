package lawpal.lawpal.domain.law.service;

import lawpal.lawpal.common.config.LawApiClient;
import lawpal.lawpal.common.exception.BaseException;
import lawpal.lawpal.common.exception.ExceptionEnum;
import lawpal.lawpal.domain.law.dto.request.*;
import lawpal.lawpal.domain.law.entity.*;
import lawpal.lawpal.domain.law.repository.*;
import lawpal.lawpal.domain.ministry.entity.Department;
import lawpal.lawpal.domain.ministry.entity.LawJointMinistry;
import lawpal.lawpal.domain.ministry.entity.Ministry;
import lawpal.lawpal.domain.ministry.repository.DepartmentRepository;
import lawpal.lawpal.domain.ministry.repository.LawJointMinistryRepository;
import lawpal.lawpal.domain.ministry.repository.MinistryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
@Transactional
public class LawService {

    private final LawApiClient lawApiClient;
    private final LawRepository lawRepository;

    private final LawArticleRepository lawArticleRepository;
    private final LawParagraphRepository lawParagraphRepository;
    private final LawSubparagraphRepository lawSubparagraphRepository;
    private final LawItemRepository lawItemRepository;
    private final LawSupplementRepository lawSupplementRepository;
    private final LawTypeRepository lawTypeRepository;

    private final MinistryRepository ministryRepository;
    private final LawJointMinistryRepository lawJointMinistryRepository;
    private final DepartmentRepository departmentRepository;
    private final LawAmendmentRepository lawAmendmentRepository;

    public void requestData(String query, String lawId, String mst) {
        boolean targeted = lawId != null || mst != null;
        if (targeted) {
            if (query == null || query.isBlank()
                    || lawId == null || !lawId.matches("[0-9]+")
                    || mst == null || !mst.matches("[0-9]+")) {
                throw new BaseException(ExceptionEnum.INVALID_INPUT_VALUE);
            }

            List<Law> matches = lawRepository.findAll().stream()
                    .filter(law -> lawId.equals(law.getLawId())
                            || mst.equals(law.getLawSerialNumber()) || query.equals(law.getName()))
                    .toList();
            if (!matches.isEmpty()) {
                if (matches.size() == 1 && lawId.equals(matches.get(0).getLawId())
                        && mst.equals(matches.get(0).getLawSerialNumber())
                        && query.equals(matches.get(0).getName())
                        && "현행".equals(matches.get(0).getHistoryCode())) {
                    return;
                }
                throw new BaseException(ExceptionEnum.DATA_INTEGRITY_VIOLATION);
            }
        }

        int page = 1;
        int numOfRows = 100;

        int totalItemCount = 0;
        int currentCount = 0;
        int nonCurrentSkipCount = 0;
        int duplicateSkipCount = 0;
        int savedCount = 0;
        int jointMinistryCount = 0;

        while (true) {

            LawListRequest lawRequest =
                    lawApiClient.fetchLawList(query, page, numOfRows);

            if (lawRequest == null || lawRequest.getLawSearch() == null) {
                throw new BaseException(ExceptionEnum.API_CALL_FAILED);
            }

            LawSearchRequest lawSearch = lawRequest.getLawSearch();
            List<LawSummaryRequest> lawList = lawSearch.getLaw();

            if (lawList == null || lawList.isEmpty()) {
                break;
            }

            System.out.println("API totalCnt = " + lawSearch.getTotalCount());
            System.out.println("현재 페이지 데이터 개수 = " + lawList.size());

            for (LawSummaryRequest item : lawList) {

                totalItemCount++;

                if (!"현행".equals(item.getHistoryCode())) {
                    nonCurrentSkipCount++;
                    continue;
                }

                currentCount++;

                if (targeted && !(lawId.equals(item.getLawId())
                        && mst.equals(item.getMst()) && query.equals(item.getLawName()))) {
                    continue;
                }

                if (lawRepository.existsByLawSerialNumber(item.getMst())) {
                    duplicateSkipCount++;
                    continue;
                }

                LawType lawType = lawTypeRepository
                        .findByTypeName(item.getLawType())
                        .orElseGet(() -> lawTypeRepository.save(
                                LawType.builder()
                                        .typeName(item.getLawType())
                                        .build()
                        ));

                String ministryCode = item.getMinistryCode();
                String ministryName = item.getMinistryName();

                boolean isJointMinistry =
                        ministryCode != null && ministryCode.contains(",");

                Ministry ministry = null;

                if (!isJointMinistry) {
                    ministry = ministryRepository
                            .findFirstByMinistryCode(ministryCode.trim())
                            .orElseGet(() -> ministryRepository.save(
                                    Ministry.builder()
                                            .ministryName(ministryName.trim())
                                            .ministryCode(ministryCode.trim())
                                            .build()
                            ));
                }

                Law law = Law.builder()
                        .lawSerialNumber(item.getMst())
                        .lawId(item.getLawId())
                        .lawKey(item.getMst())
                        .name(item.getLawName())
                        .lawType(lawType)
                        .ministry(ministry)
                        .proclamationNumber(item.getProclamationNumber())
                        .proclamationDate(item.getProclamationDate())
                        .effectiveDate(item.getEffectiveDate())
                        .detailLink(item.getDetailLink())
                        .historyCode(item.getHistoryCode())
                        .revisionType(item.getRevisionType())
                        .build();

                lawRepository.save(law);

                if (isJointMinistry) {
                    String[] ministryCodes = ministryCode.split(",");
                    String[] ministryNames = ministryName.split(",");

                    for (int i = 0; i < ministryCodes.length; i++) {
                        LawJointMinistry lawJointMinistry = LawJointMinistry.builder()
                                .law(law)
                                .ministryCode(ministryCodes[i].trim())
                                .ministryName(ministryNames[i].trim())
                                .build();

                        lawJointMinistryRepository.save(lawJointMinistry);
                        jointMinistryCount++;
                    }
                }

                if (targeted) {
                    saveLawDetail(law);
                    return;
                }

                savedCount++;
            }

            int totalCnt = Integer.parseInt(lawSearch.getTotalCount());

            if (page * numOfRows >= totalCnt) {
                break;
            }

            page++;
        }

        if (targeted) {
            log.warn("요청한 현행 법령이 목록에 없음 lawId = {}, mst = {}", lawId, mst);
            throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
        }

        System.out.println("목록 저장 완료");
        System.out.println("전체 처리 항목 수 = " + totalItemCount);
        System.out.println("현행 항목 수 = " + currentCount);
        System.out.println("현행 아님 스킵 수 = " + nonCurrentSkipCount);
        System.out.println("중복 스킵 수 = " + duplicateSkipCount);
        System.out.println("저장 개수 = " + savedCount);
        System.out.println("공동부처 저장 개수 = " + jointMinistryCount);
    }

    public void saveLawDetail(Law newLaw) {
        List<Law> laws = newLaw == null ? lawRepository.findAll() : List.of(newLaw);

        int index = 0;
        for (Law law : laws) {
            index++;
            log.info("본문 저장 진행 {}/{} lawId = {}, name = {}",
                    index,
                    laws.size(),
                    law.getLawId(),
                    law.getName());

            LawDetailRequest detail = lawApiClient.fetchLawDetail(law.getLawId());

            if (detail == null || detail.get기본정보() == null) {
                if (newLaw != null) {
                    throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                }
                log.warn("본문 저장 스킵 lawId = {}, mst = {}, name = {}",
                        law.getLawId(),
                        law.getLawSerialNumber(),
                        law.getName());
                continue;
            }

            BasicInfo basicInfo = detail.get기본정보();

            if (newLaw != null) {
                // 상세 API의 ID는 현행 본문을 반환하므로 공포·시행 정보로 목록과 판본을 대조한다.
                if (!law.getLawId().equals(basicInfo.getLawId())
                        || !law.getName().equals(basicInfo.getNameKor())
                        || !Objects.equals(law.getProclamationNumber(), basicInfo.getProclamationNo())
                        || !Objects.equals(law.getProclamationDate(), basicInfo.getProclamationDate())
                        || !Objects.equals(law.getEffectiveDate(), basicInfo.getEnforcementDate())
                        || detail.get조문() == null || detail.get조문().getUnits() == null
                        || detail.get조문().getUnits().stream().noneMatch(article ->
                                "조문".equals(article.getArticleType()) && article.getContent() != null
                                        && !article.getContent().isBlank())) {
                    log.warn("법령 상세 판본 또는 조문 확인 실패 lawId = {}, mst = {}",
                            law.getLawId(), law.getLawSerialNumber());
                    throw new BaseException(ExceptionEnum.API_MATCHING_FAILED);
                }
            } else {
                // 재수집 시 기존 하위 데이터를 남겨 중복시키지 않는다.
                // LawArticle 삭제는 paragraph/subparagraph/item까지 cascade 된다.
                lawArticleRepository.deleteAllByLaw_Id(law.getId());
                lawSupplementRepository.deleteAllByLaw_Id(law.getId());
                lawAmendmentRepository.deleteAllByLaw_Id(law.getId());
            }

            Law updateLaw = Law.builder()
                    .id(law.getId())
                    .lawSerialNumber(law.getLawSerialNumber())
                    .lawId(law.getLawId())
                    .lawKey(law.getLawKey())

                    .name(basicInfo.getNameKor() != null ? basicInfo.getNameKor() : law.getName())
                    .shortName(basicInfo.getNameShort() != null ? basicInfo.getNameShort() : law.getShortName())
                    .hanjaName(basicInfo.getNameHanja() != null ? basicInfo.getNameHanja() : law.getHanjaName())

                    .proclamationNumber(basicInfo.getProclamationNo() != null ? basicInfo.getProclamationNo() : law.getProclamationNumber())
                    .proclamationDate(basicInfo.getProclamationDate() != null ? basicInfo.getProclamationDate() : law.getProclamationDate())
                    .effectiveDate(basicInfo.getEnforcementDate() != null ? basicInfo.getEnforcementDate() : law.getEffectiveDate())

                    .revisionType(basicInfo.getRevisionType() != null ? basicInfo.getRevisionType() : law.getRevisionType())
                    .revisionClassification(basicInfo.getRevisionClassification() != null ? basicInfo.getRevisionClassification() : law.getRevisionClassification())
                    .decisionType(basicInfo.getDecisionType() != null ? basicInfo.getDecisionType() : law.getDecisionType())

                    .jointMinistry(basicInfo.getJoinMinistry() != null ? basicInfo.getJoinMinistry() : law.getJointMinistry())
                    .phoneNumber(basicInfo.getPhoneNumber() != null ? basicInfo.getPhoneNumber() : law.getPhoneNumber())
                    .language(basicInfo.getLanguage() != null ? basicInfo.getLanguage() : law.getLanguage())
                    .historyCode(basicInfo.getHistoryCode() != null ? basicInfo.getHistoryCode() : law.getHistoryCode())
                    .proclaimedYn(basicInfo.getIsProclaimed() != null ? basicInfo.getIsProclaimed() : law.getProclaimedYn())
                    .annexYn(basicInfo.getHasAnnex() != null ? basicInfo.getHasAnnex() : law.getAnnexYn())
                    .structureCode(basicInfo.getStructureCode() != null ? basicInfo.getStructureCode() : law.getStructureCode())
                    .detailLink(basicInfo.getDetailLink() != null ? basicInfo.getDetailLink() : law.getDetailLink())

                    .ministry(law.getMinistry())
                    .lawType(law.getLawType())
                    .build();

            updateLaw = lawRepository.save(updateLaw);

            if (detail.get조문() != null && detail.get조문().getUnits() != null) {
                for (ArticleUnitRequest articleRequest : detail.get조문().getUnits()) {

                    LawArticle article = LawArticle.builder()
                            .law(updateLaw)
                            .articleNumber(articleRequest.getArticleNo())
                            .articleKey(articleRequest.getArticleKey())
                            .articleTitle(articleRequest.getTitle())
                            .articleContent(articleRequest.getContent())
                            .effectiveDate(articleRequest.getEnforcementDate())
                            .changedYn(articleRequest.getIsChanged())
                            .revisionType(articleRequest.getRevisionType())
                            .movedPrevious(articleRequest.getMoveBefore())
                            .movedNext(articleRequest.getMoveAfter())
                            .articleYn(articleRequest.getArticleType())
                            .build();

                    article = lawArticleRepository.save(article);

                    if (articleRequest.getParagraph() != null) {
                        for (ParagraphRequest paragraphRequest : articleRequest.getParagraph()) {

                            LawParagraph paragraph = LawParagraph.builder()
                                    .lawArticle(article)
                                    .paragraphNumber(paragraphRequest.getParagraphNo() != null ? paragraphRequest.getParagraphNo() : "0")
                                    .content(paragraphRequest.getContent() != null ? paragraphRequest.getContent() : "")
                                    .build();

                            paragraph = lawParagraphRepository.save(paragraph);

                            if (paragraphRequest.getItem() != null) {
                                for (SubParagraphRequest subparagraphRequest : paragraphRequest.getItem()) {

                                    LawSubparagraph subparagraph = LawSubparagraph.builder()
                                            .lawParagraph(paragraph)
                                            .subparagraphNumber(subparagraphRequest.getItemNo() != null ? subparagraphRequest.getItemNo() : "0")
                                            .content(subparagraphRequest.getContent() != null ? subparagraphRequest.getContent() : "")
                                            .build();

                                    subparagraph = lawSubparagraphRepository.save(subparagraph);

                                    if (subparagraphRequest.getSubItem() != null) {
                                        for (LawItemRequest itemRequest : subparagraphRequest.getSubItem()) {
                                            if (itemRequest.getSubContent() == null || itemRequest.getSubContent().isEmpty()) {
                                                continue;
                                            }

                                            LawItem item = LawItem.builder()
                                                    .lawSubparagraph(subparagraph)
                                                    .itemNumber(itemRequest.getSubNo() != null ? itemRequest.getSubNo() : "0")
                                                    .content(String.join("\n", itemRequest.getSubContent()))
                                                    .build();

                                            lawItemRepository.save(item);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (detail.get부칙() != null && detail.get부칙().getUnits() != null) {
                for (SupplementUnitRequest supplementRequest : detail.get부칙().getUnits()) {

                    String content = supplementRequest.getContent() != null
                            ? supplementRequest.getContent().stream()
                            .flatMap(List::stream)
                            .collect(Collectors.joining("\n"))
                            : null;

                    LawSupplement supplement = LawSupplement.builder()
                            .law(updateLaw)
                            .supplementKey(supplementRequest.getKey())
                            .proclamationDate(supplementRequest.getProclamationDate())
                            .proclamationNumber(supplementRequest.getProclamationNo())
                            .content(content)
                            .build();

                    lawSupplementRepository.save(supplement);
                }
            }

            if (detail.get개정문() != null && detail.get개정문().getContents() != null) {

                String content = detail.get개정문().getContents().stream()
                        .flatMap(List::stream)
                        .collect(Collectors.joining("\n"));

                LawAmendment amendment = LawAmendment.builder()
                        .law(updateLaw)
                        .content(content)
                        .build();

                lawAmendmentRepository.save(amendment);
            }

            if (basicInfo.getDepartment() != null
                    && basicInfo.getDepartment().getUnits() != null) {

                for (DepartmentUnitRequest departmentRequest : basicInfo.getDepartment().getUnits()) {

                    if (departmentRepository.existsByDepartmentKey(departmentRequest.getDepartmentKey())) {
                        continue;
                    }

                    Department department = Department.builder()
                            .law(updateLaw)
                            .departmentKey(departmentRequest.getDepartmentKey())
                            .departmentName(departmentRequest.getDepartmentName())
                            .phoneNumber(departmentRequest.getPhoneNumber())
                            .build();

                    departmentRepository.save(department);
                }
            }
        }
    }
}
