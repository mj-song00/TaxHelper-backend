package lawpal.lawpal.domain.chat.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lawpal.lawpal.common.exception.BaseException;
import lawpal.lawpal.domain.chat.dto.request.ChatJobCreateRequest;
import lawpal.lawpal.domain.chat.dto.request.CompletedChatJobRequest;
import lawpal.lawpal.domain.chat.dto.request.FastApiChatJobRequest;
import lawpal.lawpal.domain.chat.dto.request.PreparedChatJobRequest;
import lawpal.lawpal.domain.chat.dto.response.ChatJobCreateResponse;
import lawpal.lawpal.domain.chat.dto.response.ChatJobPollResponse;
import lawpal.lawpal.domain.chat.dto.response.FastApiChatJobResponse;
import lawpal.lawpal.domain.chat.dto.response.InternalChatJobResponse;
import lawpal.lawpal.domain.chat.entity.ChatJob;
import lawpal.lawpal.domain.chat.enums.ChatJobStatus;
import lawpal.lawpal.domain.chat.repository.ChatJobRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.ArrayList;
import org.springframework.data.domain.PageRequest;
import lawpal.lawpal.domain.chat.dto.response.ChatJobRecoveryResponse;
import java.util.UUID;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;
import static lawpal.lawpal.common.exception.ExceptionEnum.CHAT_JOB_NOT_FOUND;
import static lawpal.lawpal.common.exception.ExceptionEnum.INVALID_CHAT_JOB_STATUS;

@Slf4j
@Service
public class ChatJobService {

    private static final String REGISTRATION_ERROR_MESSAGE = "AI 작업 등록에 실패했습니다.";

    private final ChatJobRepository chatJobRepository;
    private final ObjectMapper objectMapper;
    private final RestClient restClient;
    private final String aiBaseUrl;

    @Value("${taxhelper.jobs.lease-seconds:90}")
    private int leaseSeconds = 90;
    @Value("${taxhelper.jobs.max-attempts:3}")
    private int maxAttempts = 3;
    @Value("${taxhelper.jobs.max-attempt-seconds:1800}")
    private int maxAttemptSeconds = 1800;
    @Value("${taxhelper.jobs.redispatch-seconds:60}")
    private int redispatchSeconds = 60;

    public ChatJobService(
            ChatJobRepository chatJobRepository,
            ObjectMapper objectMapper,
            @Value("${taxhelper.ai.base-url:http://127.0.0.1:8000}") String aiBaseUrl
    ) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(5_000);
        requestFactory.setReadTimeout(120_000);
        this.chatJobRepository = chatJobRepository;
        this.objectMapper = objectMapper;
        this.restClient = RestClient.builder()
                .requestFactory(requestFactory)
                .build();
        this.aiBaseUrl = aiBaseUrl;
    }

    public ChatJobCreateResponse create(ChatJobCreateRequest request) {
        UUID jobId = UUID.randomUUID();
        int topK = request.topK() == null ? 5 : request.topK();
        ChatJob chatJob = ChatJob.builder()
                .jobId(jobId)
                .question(request.question().trim())
                .topK(topK)
                .status(ChatJobStatus.PREPARING)
                .build();
        chatJobRepository.saveAndFlush(chatJob);
        log.info("[CHAT_JOB] job_id={} status=PREPARING", jobId);

        try {
            FastApiChatJobResponse response = restClient.post()
                    .uri(aiBaseUrl + "/api/v1/chat/jobs")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new FastApiChatJobRequest(jobId, chatJob.getQuestion(), topK))
                    .retrieve()
                    .body(FastApiChatJobResponse.class);

            if (response == null
                    || !jobId.equals(response.jobId())
                    || response.status() != ChatJobStatus.WAITING) {
                throw new IllegalStateException("Unexpected FastAPI chat job response");
            }
            return new ChatJobCreateResponse(jobId, response.status());
        } catch (RestClientException | IllegalStateException exception) {
            int changed = chatJobRepository.failIfStatusIn(jobId, Set.of(ChatJobStatus.PREPARING),
                    REGISTRATION_ERROR_MESSAGE, chatJobRepository.databaseNow(), null);
            log.error("[CHAT_JOB] job_id={} phase=registration_failure changed={}", jobId, changed, exception);
            throw new ResponseStatusException(BAD_GATEWAY, REGISTRATION_ERROR_MESSAGE, exception);
        }
    }

    @Transactional
    public void savePrepared(UUID jobId, PreparedChatJobRequest request) {
        if (chatJobRepository.prepareIfPreparing(jobId, request.context(), request.sources(),
                chatJobRepository.databaseNow()) == 0) {
            ChatJobStatus status = getByJobId(jobId).getStatus();
            if (status != ChatJobStatus.COMPLETED && status != ChatJobStatus.FAILED) {
                throw new BaseException(INVALID_CHAT_JOB_STATUS);
            }
            return;
        }
        log.info("[CHAT_JOB] job_id={} phase=prepared", jobId);
    }

    @Transactional
    public void markWaiting(UUID jobId) {
        if (chatJobRepository.waitingIfPreparing(jobId, chatJobRepository.databaseNow()) == 0) {
            getByJobId(jobId); // Preserve 404; already advanced jobs are unchanged.
            return;
        }
        log.info("[CHAT_JOB] job_id={} status=WAITING", jobId);
    }

    @Transactional
    public InternalChatJobResponse markProcessing(UUID jobId, UUID attemptId) {
        LocalDateTime now = chatJobRepository.databaseNow();
        if (attemptId == null) throw new BaseException(INVALID_CHAT_JOB_STATUS);
        int changed = chatJobRepository.processingIfWaiting(jobId, now, attemptId,
                now.plusSeconds(leaseSeconds), maxAttempts);
        ChatJob job = getByJobId(jobId);
        // The same claim can be retried after its HTTP response was lost.
        if (changed == 0 && !(job.getStatus() == ChatJobStatus.PROCESSING
                && attemptId.equals(job.getAttemptId()) && job.getLeaseExpiresAt() != null
                && job.getLeaseExpiresAt().isAfter(now))) {
            throw new BaseException(INVALID_CHAT_JOB_STATUS);
        }
        log.info("[CHAT_JOB] job_id={} status=PROCESSING attempt_id={} changed={}", jobId, attemptId, changed);
        return InternalChatJobResponse.from(job);
    }

    @Transactional
    public void heartbeat(UUID jobId, UUID attemptId) {
        LocalDateTime now = chatJobRepository.databaseNow();
        if (chatJobRepository.renewLease(jobId, attemptId, now, now.plusSeconds(leaseSeconds),
                now.minusSeconds(maxAttemptSeconds)) == 0) {
            getByJobId(jobId);
            throw new BaseException(INVALID_CHAT_JOB_STATUS);
        }
    }

    @Transactional
    public void markCompleted(UUID jobId, CompletedChatJobRequest request) {
        if (chatJobRepository.completeIfProcessing(jobId, request.answer(),
                chatJobRepository.databaseNow(), request.attemptId()) == 0) {
            ChatJobStatus status = getByJobId(jobId).getStatus();
            if (status != ChatJobStatus.COMPLETED && status != ChatJobStatus.FAILED) {
                throw new BaseException(INVALID_CHAT_JOB_STATUS);
            }
            return;
        }
        log.info("[CHAT_JOB] job_id={} status=COMPLETED attempt_id={}", jobId, request.attemptId());
    }

    @Transactional
    public void markFailed(UUID jobId, String errorMessage, UUID attemptId) {
        Set<ChatJobStatus> allowed = attemptId == null
                ? Set.of(ChatJobStatus.PREPARING, ChatJobStatus.WAITING) : Set.of(ChatJobStatus.PROCESSING);
        if (chatJobRepository.failIfStatusIn(jobId, allowed, errorMessage,
                chatJobRepository.databaseNow(), attemptId) == 0) {
            ChatJobStatus status = getByJobId(jobId).getStatus();
            if (status != ChatJobStatus.COMPLETED && status != ChatJobStatus.FAILED) {
                throw new BaseException(INVALID_CHAT_JOB_STATUS);
            }
            return;
        }
        log.warn("[CHAT_JOB] job_id={} status=FAILED attempt_id={}", jobId, attemptId);
    }

    @Transactional
    public ChatJobRecoveryResponse recover(long afterId, int limit) {
        LocalDateTime now = chatJobRepository.databaseNow();
        int batchSize = Math.max(1, Math.min(limit, 100));
        var candidates = chatJobRepository.findRecoveryCandidates(Math.max(0, afterId), now,
                PageRequest.of(0, batchSize));
        var publish = new ArrayList<UUID>();
        for (ChatJob job : candidates) {
            UUID id = job.getJobId();
            if (chatJobRepository.failIfExhausted(id, now, maxAttempts) > 0) {
                log.warn("[CHAT_JOB] job_id={} status=FAILED reason=attempts_exhausted", id);
            } else if (chatJobRepository.recoverIfExpired(id, now,
                    now.plusSeconds(redispatchSeconds), maxAttempts) > 0) {
                publish.add(id);
                log.info("[CHAT_JOB] job_id={} status=WAITING phase=recovered", id);
            }
        }
        // Publication is outside the DB transaction. If publication/HTTP fails,
        // the next sweep finds the WAITING row again after the throttle expires.
        long cursor = candidates.size() == batchSize ? candidates.get(candidates.size() - 1).getId() : 0;
        return new ChatJobRecoveryResponse(publish, cursor);
    }

    @Transactional(readOnly = true)
    public ChatJob getByJobId(UUID jobId) {
        return chatJobRepository.findByJobId(jobId)
                .orElseThrow(() -> new BaseException(CHAT_JOB_NOT_FOUND));
    }

    @Transactional(readOnly = true)
    public InternalChatJobResponse getInternalJob(UUID jobId) {
        return InternalChatJobResponse.from(getByJobId(jobId));
    }

    @Transactional(readOnly = true)
    public ChatJobPollResponse getPublicJob(UUID jobId) {
        ChatJob chatJob = getByJobId(jobId);
        ChatJobPollResponse response;

        if (chatJob.getStatus() == ChatJobStatus.COMPLETED) {
            JsonNode sources;
            try {
                sources = objectMapper.readTree(chatJob.getSources());
            } catch (JsonProcessingException exception) {
                throw new IllegalStateException("Stored ChatJob sources are invalid", exception);
            }
            if (!sources.isArray()) {
                throw new IllegalStateException("Stored ChatJob sources must be an array");
            }
            response = new ChatJobPollResponse(
                    chatJob.getJobId(),
                    chatJob.getStatus(),
                    chatJob.getQuestion(),
                    chatJob.getAnswer(),
                    sources,
                    null
            );
        } else if (chatJob.getStatus() == ChatJobStatus.FAILED) {
            String message = chatJob.getErrorMessage();
            if (message == null || message.isBlank()) {
                message = "답변 생성에 실패했습니다.";
            }
            response = new ChatJobPollResponse(
                    chatJob.getJobId(),
                    chatJob.getStatus(),
                    null,
                    null,
                    null,
                    message
            );
        } else {
            response = new ChatJobPollResponse(
                    chatJob.getJobId(),
                    chatJob.getStatus(),
                    null,
                    null,
                    null,
                    null
            );
        }

        log.info("[CHAT_JOB] job_id={} phase=polled status={}", jobId, chatJob.getStatus());
        return response;
    }
}
