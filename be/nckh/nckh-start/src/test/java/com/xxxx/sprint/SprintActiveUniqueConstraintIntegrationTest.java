package com.xxxx.sprint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.xxxx.ddd.application.mapper.SprintMapper;
import com.xxxx.ddd.application.mapper.UserStoryMapper;
import com.xxxx.ddd.application.port.async.UserStoryEventPort;
import com.xxxx.ddd.application.service.access.WorkspaceAccessService;
import com.xxxx.ddd.application.service.sprint.SprintAppService;
import com.xxxx.ddd.application.service.sprint.impl.SprintAppServiceImpl;
import com.xxxx.ddd.common.exception.ErrorCode;
import com.xxxx.ddd.infrastructure.persistence.mapper.SprintJpaMapper;
import com.xxxx.ddd.infrastructure.persistence.mapper.WorkspaceJpaMapper;
import com.xxxx.ddd.infrastructure.persistence.repository.SprintInfrasRepositoryImpl;
import com.xxxx.ddd.infrastructure.persistence.repository.UserStoryInfrasRepositoryImpl;
import com.xxxx.ddd.infrastructure.persistence.repository.WorkspaceInfrasRepositoryImpl;
import com.xxxx.dddd.domain.exception.AppException;
import com.xxxx.dddd.domain.model.entity.Sprint;
import com.xxxx.dddd.domain.model.entity.workspace.Workspace;
import com.xxxx.dddd.domain.model.enums.SprintStatus;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@DataJpaTest(properties = {
    "spring.jpa.hibernate.ddl-auto=create",
    "spring.flyway.enabled=false",
    "spring.datasource.hikari.max-lifetime=600000",
    "spring.datasource.hikari.idle-timeout=300000",
    "spring.datasource.hikari.keepalive-time=30000",
    "spring.datasource.hikari.validation-timeout=5000",
    "spring.datasource.hikari.connection-timeout=30000",
    "spring.datasource.hikari.minimum-idle=1",
    "spring.datasource.hikari.maximum-pool-size=10"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
    SprintAppServiceImpl.class,
    SprintInfrasRepositoryImpl.class,
    WorkspaceInfrasRepositoryImpl.class,
    UserStoryInfrasRepositoryImpl.class
})
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SprintActiveUniqueConstraintIntegrationTest {

    // Root is needed to read information_schema.INNODB_TRX (PROCESS privilege).
    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4").withUsername("root");

    private static final String SET_STATUS_SQL = "UPDATE sprint SET spr_status = ? WHERE spr_id = ?";

    // Hibernate creates the schema here, so the V7 migration is applied on top of it once.
    private static boolean migrationApplied;

    @MockBean WorkspaceAccessService workspaceAccessService;
    @MockBean SprintMapper sprintMapper;
    @MockBean UserStoryMapper userStoryMapper;
    @MockBean UserStoryEventPort userStoryEventPort;

    @Autowired SprintAppService sprintAppService;
    @Autowired SprintJpaMapper sprintJpaMapper;
    @Autowired WorkspaceJpaMapper workspaceJpaMapper;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired DataSource dataSource;

    private ExecutorService executor;
    private Workspace workspace;
    private String sprintOneId;
    private String sprintTwoId;

    @BeforeEach
    void setUp() {
        if (!migrationApplied) {
            new ResourceDatabasePopulator(new ClassPathResource(
                    "db/migration/V7__unique_active_sprint_per_workspace.sql")).execute(dataSource);
            migrationApplied = true;
        }

        executor = Executors.newFixedThreadPool(2);

        // Each test gets its own workspace, so active sprints from other tests never collide.
        workspace = createWorkspace("Unique active sprint test workspace");
        sprintOneId = createSprint(workspace, "Sprint 1");
        sprintTwoId = createSprint(workspace, "Sprint 2");
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        executor.shutdownNow();
        executor.awaitTermination(5, TimeUnit.SECONDS);
    }

    @Test
    @Timeout(20)
    void secondInProgressSprintInSameWorkspace_isRejectedByDatabase() {
        // Plain SQL with no workspace lock, like a manual UPDATE or a code path that forgot the lock.
        jdbcTemplate.update(SET_STATUS_SQL, "InProgress", sprintOneId);

        assertThatThrownBy(() -> jdbcTemplate.update(SET_STATUS_SQL, "InProgress", sprintTwoId))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uk_sprint_one_active_per_wsp");

        assertThat(statusOf(sprintOneId)).isEqualTo("InProgress");
        assertThat(statusOf(sprintTwoId)).isEqualTo("ToDo");
    }

    @Test
    @Timeout(20)
    void nonActiveSprintsAndOtherWorkspaces_doNotCompeteForTheKey() {
        String otherWorkspaceSprintId = createSprint(createWorkspace("Other workspace"), "Other sprint");

        assertThatCode(() -> {
            // Any number of Done sprints map to NULL in the generated column.
            jdbcTemplate.update(SET_STATUS_SQL, "Done", sprintOneId);
            jdbcTemplate.update(SET_STATUS_SQL, "Done", sprintTwoId);
            // One active sprint per workspace, so two workspaces may each have one.
            jdbcTemplate.update(SET_STATUS_SQL, "InProgress", createSprint(workspace, "Sprint 3"));
            jdbcTemplate.update(SET_STATUS_SQL, "InProgress", otherWorkspaceSprintId);
        }).doesNotThrowAnyException();
    }

    @Test
    @Timeout(30)
    void startSprint_whenWriterBypassedWorkspaceLock_isRejectedWithAlreadyActive() throws Exception {
        CountDownLatch bypassWriterUpdated = new CountDownLatch(1);
        CountDownLatch commitBypassWriter = new CountDownLatch(1);

        // T1 activates sprint 1 without taking the workspace lock and keeps the change uncommitted.
        Future<?> bypassWriter = executor.submit(() -> transactionTemplate.executeWithoutResult(ignored -> {
            jdbcTemplate.update(SET_STATUS_SQL, "InProgress", sprintOneId);
            bypassWriterUpdated.countDown();
            awaitLatch(commitBypassWriter);
        }));
        assertThat(bypassWriterUpdated.await(10, TimeUnit.SECONDS)).isTrue();

        // T2 gets the workspace lock and passes the existsActive check (T1 is not committed yet),
        // then its flush waits on the unique index entry T1 holds.
        Future<Throwable> start = executor.submit(() -> {
            try {
                sprintAppService.startSprint(sprintTwoId);
                return null;
            } catch (RuntimeException exception) {
                return exception;
            }
        });

        awaitOneLockWait();
        commitBypassWriter.countDown();
        bypassWriter.get(10, TimeUnit.SECONDS);

        assertThat(start.get(10, TimeUnit.SECONDS))
                .isInstanceOf(AppException.class)
                .extracting(exception -> ((AppException) exception).getErrorCode())
                .isEqualTo(ErrorCode.SPRINT_ALREADY_ACTIVE);

        assertThat(statusOf(sprintOneId)).isEqualTo("InProgress");
        assertThat(statusOf(sprintTwoId)).isEqualTo("ToDo");
    }

    private Workspace createWorkspace(String name) {
        return transactionTemplate.execute(ignored ->
                workspaceJpaMapper.saveAndFlush(Workspace.builder().name(name).build()));
    }

    private String createSprint(Workspace workspace, String name) {
        return transactionTemplate.execute(ignored -> sprintJpaMapper.saveAndFlush(Sprint.builder()
                .name(name)
                .status(SprintStatus.ToDo)
                .workspace(workspace)
                .build()).getId());
    }

    private String statusOf(String sprintId) {
        return jdbcTemplate.queryForObject(
                "SELECT spr_status FROM sprint WHERE spr_id = ?", String.class, sprintId);
    }

    private void awaitOneLockWait() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Integer waiting = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.INNODB_TRX WHERE trx_state = 'LOCK WAIT'",
                    Integer.class);
            if (waiting != null && waiting >= 1) {
                return;
            }
            // InnoDB refreshes the INNODB_TRX cache only if it was last read more than 100 ms ago,
            // so polling faster keeps returning a stale snapshot.
            Thread.sleep(200);
        }
        throw new IllegalStateException("startSprint never blocked on the unique index, INNODB_TRX="
                + jdbcTemplate.queryForList("SELECT trx_id, trx_state, trx_query FROM information_schema.INNODB_TRX")
                + ", user=" + jdbcTemplate.queryForObject("SELECT CURRENT_USER()", String.class));
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for latch");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Test interrupted", exception);
        }
    }
}
