package lawpal.lawpal.domain.chat.repository;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
import lawpal.lawpal.domain.chat.dto.request.CompletedChatJobRequest;
import lawpal.lawpal.domain.chat.dto.request.PreparedChatJobRequest;
import lawpal.lawpal.domain.chat.entity.ChatJob;
import lawpal.lawpal.domain.chat.enums.ChatJobStatus;
import lawpal.lawpal.domain.chat.service.ChatJobService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.*;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;
import static lawpal.lawpal.domain.chat.enums.ChatJobStatus.*;

/** Opt-in only: disposable PostgreSQL, no application configuration or development DB fallback. */
@EnabledIfEnvironmentVariable(named = "TAXHELPER_CAS_TEST_URL",
        matches = "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/taxhelper_cas_test")
class ChatJobPostgresIntegrationTest {
    static AnnotationConfigApplicationContext context;
    static ChatJobRepository repository;
    static ChatJobService service;
    static final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    static final UUID ATTEMPT = UUID.randomUUID();
    static final LocalDateTime NOW = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);

    @Configuration
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = ChatJobRepository.class)
    static class DatabaseOnlyConfiguration {
        @Bean DataSource dataSource() {
            return new DriverManagerDataSource(System.getenv("TAXHELPER_CAS_TEST_URL"),
                    "cas_test", System.getenv("TAXHELPER_CAS_TEST_PASSWORD"));
        }
        @Bean LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource dataSource) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(dataSource);
            factory.setPackagesToScan("lawpal.lawpal.domain.chat.entity");
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "create-drop"));
            return factory;
        }
        @Bean PlatformTransactionManager transactionManager(EntityManagerFactory factory) {
            return new JpaTransactionManager(factory);
        }
        @Bean ChatJobService chatJobService(ChatJobRepository repository) {
            return new ChatJobService(repository, mapper, "http://unused.test");
        }
    }

    @BeforeAll static void openIsolatedDatabase() throws Exception {
        // Connection parameters are explicit opt-in values, never application.yml or .env.
        context = new AnnotationConfigApplicationContext(DatabaseOnlyConfiguration.class);
        repository = context.getBean(ChatJobRepository.class);
        service = context.getBean(ChatJobService.class);
        try (var connection = context.getBean(DataSource.class).getConnection()) {
            assertEquals("PostgreSQL", connection.getMetaData().getDatabaseProductName());
            assertEquals("taxhelper_cas_test", connection.getCatalog());
        }
    }
    @AfterAll static void closeIsolatedDatabase() {
        if (context != null) context.close();
    }
    @AfterEach void removeTestRows() { repository.deleteAllInBatch(); }

    private UUID seed(ChatJobStatus status) {
        ChatJob job = ChatJob.builder().jobId(UUID.randomUUID()).question("question").topK(5)
                .status(status).attemptId(ATTEMPT).leaseExpiresAt(NOW.plusDays(1)).context("original context").sources("[]")
                .answer(status == COMPLETED ? "original answer" : null)
                .errorMessage(status == FAILED ? "original error" : null)
                .processingStartedAt(status == PROCESSING || status == COMPLETED || status == FAILED ? NOW : null)
                .completedAt(status == COMPLETED || status == FAILED ? NOW : null).build();
        return repository.saveAndFlush(job).getJobId(); // repository transaction commits before callbacks/threads
    }

    @Test void conditionalUpdatesRespectStateMatrix() {
        List<BiFunction<UUID, LocalDateTime, Integer>> updates = List.of(
                (id, now) -> repository.prepareIfPreparing(id, "new context", "[1]", now),
                repository::waitingIfPreparing,
                (id, now) -> repository.processingIfWaiting(id, now, ATTEMPT, now.plusSeconds(90), 3),
                (id, now) -> repository.completeIfProcessing(id, "new answer", now, ATTEMPT),
                (id, now) -> repository.failIfStatusIn(id, Set.of(PREPARING, WAITING, PROCESSING), "new error", now,
                        repository.findByJobId(id).orElseThrow().getStatus() == PROCESSING ? ATTEMPT : null));
        List<Set<ChatJobStatus>> allowed = List.of(Set.of(PREPARING), Set.of(PREPARING),
                Set.of(WAITING), Set.of(PROCESSING), Set.of(PREPARING, WAITING, PROCESSING));
        List<ChatJobStatus> targets = List.of(PREPARING, WAITING, PROCESSING, COMPLETED, FAILED);
        for (ChatJobStatus start : ChatJobStatus.values()) {
            for (int i = 0; i < updates.size(); i++) {
                UUID id = seed(start);
                var before = mapper.valueToTree(repository.findByJobId(id).orElseThrow());
                int changed = updates.get(i).apply(id, NOW.plusSeconds(1));
                ChatJob after = repository.findByJobId(id).orElseThrow();
                assertEquals(allowed.get(i).contains(start) ? 1 : 0, changed, start + "/" + i);
                if (changed == 0) assertEquals(before, mapper.valueToTree(after));
                else {
                    assertEquals(targets.get(i), after.getStatus());
                    assertEquals(NOW.plusSeconds(1), after.getUpdatedAt());
                    if (i == 0) { assertEquals("new context", after.getContext()); assertEquals("[1]", after.getSources()); }
                    if (i == 2) assertEquals(NOW.plusSeconds(1), after.getProcessingStartedAt());
                    if (i == 3) { assertEquals("new answer", after.getAnswer()); assertNull(after.getErrorMessage()); }
                    if (i == 4) assertEquals("new error", after.getErrorMessage());
                    if (i >= 3) assertEquals(NOW.plusSeconds(1), after.getCompletedAt());
                }
            }
            UUID id = seed(start);
            var before = mapper.valueToTree(repository.findByJobId(id).orElseThrow());
            assertEquals(start == PREPARING ? 1 : 0,
                    repository.failIfStatusIn(id, Set.of(PREPARING), "registration error", NOW.plusSeconds(1), null));
            if (start != PREPARING) assertEquals(before, mapper.valueToTree(repository.findByJobId(id).orElseThrow()));
        }
    }

    @Test void completedThenFailedAndDuplicatesPreserveEveryField() {
        UUID completed = seed(PROCESSING);
        service.markCompleted(completed, new CompletedChatJobRequest("first answer", ATTEMPT));
        UUID failed = seed(PROCESSING);
        service.markFailed(failed, "first error", ATTEMPT);
        for (UUID id : List.of(completed, failed)) {
            var before = mapper.valueToTree(repository.findByJobId(id).orElseThrow());
            for (int repeat = 0; repeat < 2; repeat++) {
                service.markFailed(id, "late error", ATTEMPT);
                service.markCompleted(id, new CompletedChatJobRequest("late answer", ATTEMPT));
                service.markWaiting(id);
                service.savePrepared(id, new PreparedChatJobRequest("late context", "[2]"));
                // Even an erroneous caller supplying terminal states cannot bypass the query guard.
                assertEquals(0, repository.failIfStatusIn(id, EnumSet.allOf(ChatJobStatus.class), "bad", NOW.plusDays(1), ATTEMPT));
                assertEquals(before, mapper.valueToTree(repository.findByJobId(id).orElseThrow()));
            }
        }
    }

    @Test void concurrentClaimsHaveSingleWinner() throws Exception {
        UUID id = seed(WAITING);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        Callable<Integer> claim = () -> {
            ready.countDown();
            if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start gate timeout");
            return repository.processingIfWaiting(id, NOW.plusSeconds(1), UUID.randomUUID(), NOW.plusMinutes(2), 3);
        };
        try {
            Future<Integer> first = pool.submit(claim), second = pool.submit(claim);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(1, first.get(10, TimeUnit.SECONDS) + second.get(10, TimeUnit.SECONDS));
            assertEquals(PROCESSING, repository.findByJobId(id).orElseThrow().getStatus());
        } finally { start.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)); }
    }

    @Test void completionAndFailurePreserveWinningTerminalState() throws Exception {
        UUID id = seed(PROCESSING);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
        try {
            Future<Integer> completed = pool.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start gate timeout");
                return repository.completeIfProcessing(id, "winning answer", NOW.plusSeconds(1), ATTEMPT);
            });
            Future<Integer> failed = pool.submit(() -> {
                ready.countDown();
                if (!start.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("start gate timeout");
                return repository.failIfStatusIn(id, Set.of(PROCESSING), "winning error", NOW.plusSeconds(2), ATTEMPT);
            });
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            int success = completed.get(10, TimeUnit.SECONDS), failure = failed.get(10, TimeUnit.SECONDS);
            assertEquals(1, success + failure);
            ChatJob winner = repository.findByJobId(id).orElseThrow();
            assertEquals(success == 1 ? COMPLETED : FAILED, winner.getStatus());
            assertEquals(success == 1 ? "winning answer" : null, winner.getAnswer());
            assertEquals(success == 1 ? null : "winning error", winner.getErrorMessage());
            assertEquals(NOW.plusSeconds(success == 1 ? 1 : 2), winner.getCompletedAt());
            var snapshot = mapper.valueToTree(winner);
            service.markFailed(id, "late error", ATTEMPT);
            service.markCompleted(id, new CompletedChatJobRequest("late answer", ATTEMPT));
            assertEquals(snapshot, mapper.valueToTree(repository.findByJobId(id).orElseThrow()));
        } finally { start.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS)); }
    }

    @Test void foreignAndExpiredAttemptsCannotFinalizeOrRenew() throws Exception {
        UUID id = seed(PROCESSING);
        UUID foreign = UUID.randomUUID();
        var before = mapper.valueToTree(repository.findByJobId(id).orElseThrow());
        assertThrows(RuntimeException.class, () -> service.markCompleted(id, new CompletedChatJobRequest("stale", foreign)));
        assertThrows(RuntimeException.class, () -> service.markFailed(id, "stale", foreign));
        assertThrows(RuntimeException.class, () -> service.markFailed(id, "legacy", null));
        assertThrows(RuntimeException.class, () -> service.heartbeat(id, foreign));
        assertEquals(before, mapper.valueToTree(repository.findByJobId(id).orElseThrow()));
        try (var connection = context.getBean(DataSource.class).getConnection();
             var statement = connection.prepareStatement("update chat_jobs set leaseexpiresat = ? where jobid = ?")) {
            statement.setObject(1, repository.databaseNow().minusSeconds(1));
            statement.setObject(2, id);
            assertEquals(1, statement.executeUpdate());
        }
        assertThrows(RuntimeException.class, () -> service.markCompleted(id, new CompletedChatJobRequest("expired", ATTEMPT)));
        assertThrows(RuntimeException.class, () -> service.markFailed(id, "expired", ATTEMPT));
        assertThrows(RuntimeException.class, () -> service.heartbeat(id, ATTEMPT));
        assertEquals(PROCESSING, repository.findByJobId(id).orElseThrow().getStatus());
    }

    @Test void repeatedClaimIsIdempotentAndHeartbeatExtendsLease() {
        UUID id = seed(WAITING);
        UUID attempt = UUID.randomUUID();
        var first = service.markProcessing(id, attempt);
        var retry = service.markProcessing(id, attempt);
        assertEquals(1, retry.attemptCount());
        assertEquals(first.leaseExpiresAt(), retry.leaseExpiresAt());
        service.heartbeat(id, attempt);
        assertFalse(repository.findByJobId(id).orElseThrow().getLeaseExpiresAt().isBefore(java.time.OffsetDateTime.parse(first.leaseExpiresAt()).toLocalDateTime()));
        assertThrows(RuntimeException.class, () -> service.markProcessing(id, UUID.randomUUID()));
        service.markCompleted(id, new CompletedChatJobRequest("answer", attempt));
        assertEquals(COMPLETED, repository.findByJobId(id).orElseThrow().getStatus());
    }

    private void expire(UUID id) throws Exception {
        try (var connection = context.getBean(DataSource.class).getConnection();
             var statement = connection.prepareStatement("update chat_jobs set leaseexpiresat = ? where jobid = ?")) {
            statement.setObject(1, repository.databaseNow().minusSeconds(1));
            statement.setObject(2, id);
            assertEquals(1, statement.executeUpdate());
        }
    }

    @Test void recoveredAttemptRejectsLateCallbacksFromPreviousOwner() throws Exception {
        UUID id = seed(WAITING), old = UUID.randomUUID(), current = UUID.randomUUID();
        service.markProcessing(id, old);
        expire(id);
        assertTrue(service.recover(0, 100).jobIds().contains(id));
        service.markProcessing(id, current);
        var before = mapper.valueToTree(repository.findByJobId(id).orElseThrow());
        assertThrows(RuntimeException.class, () -> service.markCompleted(id, new CompletedChatJobRequest("stale", old)));
        assertThrows(RuntimeException.class, () -> service.markFailed(id, "stale", old));
        assertThrows(RuntimeException.class, () -> service.heartbeat(id, old));
        assertEquals(before, mapper.valueToTree(repository.findByJobId(id).orElseThrow()));
        service.markCompleted(id, new CompletedChatJobRequest("current answer", current));
        assertEquals("current answer", repository.findByJobId(id).orElseThrow().getAnswer());
        assertEquals(2, repository.findByJobId(id).orElseThrow().getAttemptCount());
    }

    @Test void maximumAttemptsBecomeFailedAndPreserveTerminalState() throws Exception {
        UUID id = seed(WAITING);
        for (int i = 1; i <= 3; i++) {
            service.markProcessing(id, UUID.randomUUID());
            expire(id);
            var recovered = service.recover(0, 100);
            assertEquals(i < 3, recovered.jobIds().contains(id));
        }
        ChatJob failed = repository.findByJobId(id).orElseThrow();
        assertEquals(FAILED, failed.getStatus());
        assertEquals(3, failed.getAttemptCount());
        var snapshot = mapper.valueToTree(failed);
        assertThrows(RuntimeException.class, () -> service.markProcessing(id, UUID.randomUUID()));
        service.markCompleted(id, new CompletedChatJobRequest("late", failed.getAttemptId()));
        service.markFailed(id, "late", failed.getAttemptId());
        service.recover(0, 100);
        assertEquals(snapshot, mapper.valueToTree(repository.findByJobId(id).orElseThrow()));
    }

    @Test void lostPublicationIsRetriedButLiveJobsAndTerminalJobsAreUntouched() throws Exception {
        UUID waiting = seed(WAITING), live = seed(PROCESSING), completed = seed(COMPLETED), failed = seed(FAILED);
        // seed() supplies a future lease even for WAITING; make it dispatchable.
        expire(waiting);
        var snapshots = List.of(live, completed, failed).stream()
                .map(id -> mapper.valueToTree(repository.findByJobId(id).orElseThrow())).toList();
        assertEquals(List.of(waiting), service.recover(0, 100).jobIds());
        assertTrue(service.recover(0, 100).jobIds().isEmpty());
        expire(waiting); // Simulate the redispatch deadline after a publish/response loss.
        assertEquals(List.of(waiting), service.recover(0, 100).jobIds());
        assertEquals(snapshots, List.of(live, completed, failed).stream()
                .map(id -> mapper.valueToTree(repository.findByJobId(id).orElseThrow())).toList());
    }

    @Test void concurrentRecoveryLoopsScheduleOnlyOnePublication() throws Exception {
        UUID id = seed(PROCESSING);
        expire(id);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Integer> recover = () -> { start.await(); return service.recover(0, 100).jobIds().size(); };
        try {
            Future<Integer> a = pool.submit(recover), b = pool.submit(recover);
            start.countDown();
            assertEquals(1, a.get(10, TimeUnit.SECONDS) + b.get(10, TimeUnit.SECONDS));
            assertEquals(WAITING, repository.findByJobId(id).orElseThrow().getStatus());
            assertNull(repository.findByJobId(id).orElseThrow().getAttemptId());
        } finally { start.countDown(); pool.shutdownNow(); }
    }
}
