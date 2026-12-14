package com.modelgateway.ledger;

import static org.junit.jupiter.api.Assertions.*;

import com.modelgateway.alert.AlertService;
import com.modelgateway.billing.BudgetService;
import com.modelgateway.core.GatewayException;
import com.modelgateway.ledger.AttemptRecord.Outcome;
import com.modelgateway.upstream.TokenUsage;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.mysql.MySQLContainer;

/** Real MySQL, isolated from all application databases and external model providers. */
@EnabledIfSystemProperty(named = "gateway.mysql.it", matches = "true")
class MySqlLedgerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-21T02:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate DAY = LocalDate.now(CLOCK);
    private static MySQLContainer mysql;
    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static LedgerRepository ledger;

    @BeforeAll
    static void startMySqlAndVerifyUpgrade() {
        mysql = new MySQLContainer("mysql:8.4")
                .withDatabaseName("gateway_it")
                .withUsername("gateway_test")
                .withPassword("test-only-password");
        mysql.start();
        dataSource = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        jdbc = new JdbcTemplate(dataSource);
        ledger = new LedgerRepository(jdbc);

        // Exercise a populated V2 schema upgraded by the production V3 script.
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("2")).load().migrate();
        ledger.insert(attempt("legacy", Outcome.SUCCESS, "0.12345678"));
        Flyway flyway = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load();
        flyway.migrate();
        flyway.validate();
        assertEquals("3", flyway.info().current().getVersion().getVersion());
        assertEquals(0, new BigDecimal("0.12345678").compareTo(ledger.spent("finance", "CNY", DAY)));
        assertThrows(DuplicateKeyException.class, () -> ledger.insert(attempt("legacy", Outcome.SUCCESS, "0.1")));
    }

    @AfterAll
    static void stopMySql() {
        if (mysql != null) {
            mysql.stop();
        }
    }

    @BeforeEach
    void resetIsolatedLedger() {
        jdbc.update("DELETE FROM gw_call_attempt");
    }

    @Test
    void migrationAndLedgerUseRealMySql() throws Exception {
        try (var connection = dataSource.getConnection()) {
            assertEquals("MySQL", connection.getMetaData().getDatabaseProductName());
            assertEquals("gateway_it", connection.getCatalog());
        }
        ledger.insert(attempt("decimal", Outcome.PENDING, "0.12345678"));
        assertEquals(0, new BigDecimal("0.12345678").compareTo(ledger.spent("finance", "CNY", DAY)));
        assertThrows(DuplicateKeyException.class, () -> ledger.insert(attempt("decimal", Outcome.PENDING, "0.2")));
        ledger.completeAttempt(attempt("decimal", Outcome.SUCCESS, "0.01020304"));
        assertEquals("SUCCESS", ledger.attempts("decimal").getFirst().get("outcome"));
        assertEquals(0, new BigDecimal("0.01020304").compareTo(ledger.spent("finance", "CNY", DAY)));
        assertThrows(IllegalStateException.class, () -> ledger.completeAttempt(attempt("decimal", Outcome.SUCCESS, "0.5")));
    }

    @Test
    void competingTerminalUpdatesHaveExactlyOneWinner() throws Exception {
        ledger.insert(attempt("race", Outcome.PENDING, "0.4"));
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var a = pool.submit(() -> { start.await(); return tryComplete("0.1"); });
            var b = pool.submit(() -> { start.await(); return tryComplete("0.2"); });
            start.countDown();
            boolean first = a.get();
            boolean second = b.get();
            assertNotEquals(first, second);
            assertEquals(0, new BigDecimal(first ? "0.1" : "0.2")
                    .compareTo(ledger.spent("finance", "CNY", DAY)));
        }
        assertEquals(1, ledger.attempts("race").size());
    }

    @Test
    void rolledBackSettlementLeavesDurablePendingExposure() {
        ledger.insert(attempt("rollback", Outcome.PENDING, "0.4"));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        tx.executeWithoutResult(status -> {
            ledger.completeAttempt(attempt("rollback", Outcome.SUCCESS, "0.1"));
            status.setRollbackOnly();
        });
        var reopened = new LedgerRepository(new JdbcTemplate(
                new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword())));
        assertEquals("PENDING", reopened.attempts("rollback").getFirst().get("outcome"));
        assertEquals(0, new BigDecimal("0.4").compareTo(reopened.spent("finance", "CNY", DAY)));
    }

    @Test
    void recoveryRetainsExposureAndReconstructedBudgetRejectsOverspend() {
        ledger.insert(attempt("pending", Outcome.PENDING, "0.4"));
        ledger.insert(attempt("success", Outcome.SUCCESS, "0.2"));
        ledger.insert(attempt("unknown", Outcome.UNKNOWN, "0.1"));
        assertEquals(1, ledger.recoverPendingAttempts());
        assertEquals(0, ledger.recoverPendingAttempts());
        assertEquals("RESTART_RECOVERY", ledger.attempts("pending").getFirst().get("failure_kind"));
        assertEquals("UNKNOWN", ledger.attempts("pending").getFirst().get("outcome"));
        assertEquals("SUCCESS", ledger.attempts("success").getFirst().get("outcome"));
        var budget = new BudgetService(Map.of("finance", Map.of("CNY", BigDecimal.ONE)),
                ledger, new AlertService(List.of(), CLOCK, Duration.ofMinutes(10)),
                List.of(), CLOCK, ZoneOffset.UTC);
        assertEquals(0, new BigDecimal("0.7").compareTo((BigDecimal) budget.snapshot("finance", "CNY").get("spent")));
        assertThrows(GatewayException.class, () -> budget.reserve("finance", "CNY", new BigDecimal("0.31")));
        var first = ledger.unresolvedAttempts(0, 1).getFirst();
        assertEquals("pending", first.get("request_id"));
        var next = ledger.unresolvedAttempts(((Number) first.get("id")).longValue(), 1).getFirst();
        assertEquals("unknown", next.get("request_id"));
        assertTrue(ledger.unresolvedAttempts(((Number) next.get("id")).longValue(), 1).isEmpty());
        assertEquals(2, ledger.billableTotals("dashscope", DAY).get("qwen-plus").unknownAttempts());
    }

    private boolean tryComplete(String cost) {
        try {
            ledger.completeAttempt(attempt("race", Outcome.SUCCESS, cost));
            return true;
        } catch (IllegalStateException rejected) {
            return false;
        }
    }

    private static AttemptRecord attempt(String request, Outcome outcome, String cost) {
        return new AttemptRecord(request, null, 1, "ck-test", "finance", "test", "standard",
                "dashscope", "qwen-plus", "DOMESTIC", null, null, "test-fp", outcome,
                null, null, new TokenUsage(10, 0, 0, 5, 0), new BigDecimal(cost),
                outcome == Outcome.PENDING || outcome == Outcome.UNKNOWN, "CNY", "test-hash",
                0, DAY, CLOCK.instant());
    }
}
