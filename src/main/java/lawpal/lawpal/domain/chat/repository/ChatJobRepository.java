package lawpal.lawpal.domain.chat.repository;

import lawpal.lawpal.domain.chat.entity.ChatJob;
import lawpal.lawpal.domain.chat.enums.ChatJobStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface ChatJobRepository extends JpaRepository<ChatJob, Long> {
    Optional<ChatJob> findByJobId(UUID jobId);

    // Lease timestamps use the database clock in UTC, independent of the JVM timezone.
    @Query(value = "select timezone('UTC', clock_timestamp())", nativeQuery = true)
    LocalDateTime databaseNow();

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            update ChatJob j set j.context = :context, j.sources = :sources, j.updatedAt = :now
            where j.jobId = :jobId and j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.PREPARING
            """)
    int prepareIfPreparing(@Param("jobId") UUID jobId, @Param("context") String context,
                           @Param("sources") String sources, @Param("now") LocalDateTime now);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            update ChatJob j set j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.WAITING,
                j.updatedAt = :now
            where j.jobId = :jobId and j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.PREPARING
            """)
    int waitingIfPreparing(@Param("jobId") UUID jobId, @Param("now") LocalDateTime now);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            update ChatJob j set j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.PROCESSING,
                j.processingStartedAt = :now, j.updatedAt = :now,
                j.attemptId = :attemptId, j.leaseExpiresAt = :expires, j.attemptCount = j.attemptCount + 1
            where j.jobId = :jobId and j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.WAITING
                and j.attemptCount < :maxAttempts
            """)
    int processingIfWaiting(@Param("jobId") UUID jobId, @Param("now") LocalDateTime now,
                            @Param("attemptId") UUID attemptId, @Param("expires") LocalDateTime expires,
                            @Param("maxAttempts") int maxAttempts);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            update ChatJob j set j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.COMPLETED,
                j.answer = :answer, j.errorMessage = null, j.completedAt = :now, j.updatedAt = :now
            where j.jobId = :jobId and j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.PROCESSING
                and j.attemptId = :attemptId and j.leaseExpiresAt > :now
            """)
    int completeIfProcessing(@Param("jobId") UUID jobId, @Param("answer") String answer,
                             @Param("now") LocalDateTime now, @Param("attemptId") UUID attemptId);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            update ChatJob j set j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.FAILED,
                j.errorMessage = :errorMessage, j.completedAt = :now, j.updatedAt = :now
            where j.jobId = :jobId and j.status in :expectedStatuses
                and ((:attemptId is null and j.status in (lawpal.lawpal.domain.chat.enums.ChatJobStatus.PREPARING,
                    lawpal.lawpal.domain.chat.enums.ChatJobStatus.WAITING))
                    or (j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.PROCESSING
                        and j.attemptId = :attemptId and j.leaseExpiresAt > :now))
            """)
    int failIfStatusIn(@Param("jobId") UUID jobId,
                       @Param("expectedStatuses") Collection<ChatJobStatus> expectedStatuses,
                       @Param("errorMessage") String errorMessage, @Param("now") LocalDateTime now,
                       @Param("attemptId") UUID attemptId);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            update ChatJob j set j.leaseExpiresAt = :expires, j.updatedAt = :now
            where j.jobId = :jobId and j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.PROCESSING
                and j.attemptId = :attemptId and j.leaseExpiresAt > :now
                and j.processingStartedAt > :startedAfter
            """)
    int renewLease(@Param("jobId") UUID jobId, @Param("attemptId") UUID attemptId,
                   @Param("now") LocalDateTime now, @Param("expires") LocalDateTime expires,
                   @Param("startedAfter") LocalDateTime startedAfter);

    @Query("""
            select j from ChatJob j where j.id > :afterId
                and j.status in (lawpal.lawpal.domain.chat.enums.ChatJobStatus.WAITING,
                                 lawpal.lawpal.domain.chat.enums.ChatJobStatus.PROCESSING)
                and (j.leaseExpiresAt is null or j.leaseExpiresAt <= :now)
            order by j.id
            """)
    java.util.List<ChatJob> findRecoveryCandidates(@Param("afterId") long afterId,
            @Param("now") LocalDateTime now, org.springframework.data.domain.Pageable page);

    // WAITING lease is a redispatch throttle, never a claim prerequisite. Persist
    // it before publishing so multiple recovery loops cannot flood the queue.
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            update ChatJob j set j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.WAITING,
                j.attemptId = null, j.leaseExpiresAt = :nextDispatch, j.updatedAt = :now
            where j.jobId = :jobId and j.attemptCount < :maxAttempts
                and j.status in (lawpal.lawpal.domain.chat.enums.ChatJobStatus.WAITING,
                                 lawpal.lawpal.domain.chat.enums.ChatJobStatus.PROCESSING)
                and (j.leaseExpiresAt is null or j.leaseExpiresAt <= :now)
            """)
    int recoverIfExpired(@Param("jobId") UUID jobId, @Param("now") LocalDateTime now,
            @Param("nextDispatch") LocalDateTime nextDispatch, @Param("maxAttempts") int maxAttempts);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            update ChatJob j set j.status = lawpal.lawpal.domain.chat.enums.ChatJobStatus.FAILED,
                j.errorMessage = '작업의 최대 실행 횟수를 초과했습니다.', j.completedAt = :now, j.updatedAt = :now
            where j.jobId = :jobId and j.attemptCount >= :maxAttempts
                and j.status in (lawpal.lawpal.domain.chat.enums.ChatJobStatus.WAITING,
                                 lawpal.lawpal.domain.chat.enums.ChatJobStatus.PROCESSING)
                and (j.leaseExpiresAt is null or j.leaseExpiresAt <= :now)
            """)
    int failIfExhausted(@Param("jobId") UUID jobId, @Param("now") LocalDateTime now,
            @Param("maxAttempts") int maxAttempts);
}
