package com.modelgateway.ledger;

import static org.junit.jupiter.api.Assertions.*;

import com.modelgateway.alert.AlertService;
import com.modelgateway.billing.BudgetService;
import com.modelgateway.ledger.AttemptRecord.Outcome;
import com.modelgateway.support.TestDatabase;
import com.modelgateway.upstream.TokenUsage;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AttemptRecoveryTest {

    private final Clock clock = Clock.fixed(Instant.parse("2026-10-21T02:00:00Z"), ZoneOffset.UTC);
    private final LocalDate day = LocalDate.now(clock);
    private final LedgerRepository ledger = new LedgerRepository(TestDatabase.migrated());

    @Test
    void exclusiveStartupRecoveryRetainsExposureAndDoesNotRewriteTerminalAttempts() {
        ledger.insert(attempt("pending", Outcome.PENDING, "0.40"));
        ledger.insert(attempt("unknown", Outcome.UNKNOWN, "0.10"));
        ledger.insert(attempt("success", Outcome.SUCCESS, "0.20"));
        ledger.insert(attempt("failed", Outcome.FAILED, "0.00"));

        assertEquals(1, ledger.recoverPendingAttempts());
        assertEquals(0, ledger.recoverPendingAttempts());
        var recovered = ledger.attempts("pending").getFirst();
        assertEquals("UNKNOWN", recovered.get("outcome"));
        assertEquals("RESTART_RECOVERY", recovered.get("failure_kind"));
        assertEquals(Boolean.TRUE, recovered.get("cost_estimated"));
        assertEquals("UNKNOWN", ledger.attempts("unknown").getFirst().get("outcome"));
        assertEquals("SUCCESS", ledger.attempts("success").getFirst().get("outcome"));
        assertEquals("FAILED", ledger.attempts("failed").getFirst().get("outcome"));
        assertEquals(0, new BigDecimal("0.70").compareTo(ledger.spent("finance", "CNY", day)));

        var alerts = new AlertService(List.of(), clock, Duration.ofMinutes(10));
        var budget = new BudgetService(Map.of("finance", Map.of("CNY", BigDecimal.ONE)),
                ledger, alerts, List.of(), clock, ZoneOffset.UTC);
        assertEquals(0, new BigDecimal("0.70").compareTo((BigDecimal) budget.snapshot("finance", "CNY").get("spent")));
        assertThrows(com.modelgateway.core.GatewayException.class,
                () -> budget.reserve("finance", "CNY", new BigDecimal("0.31")));
        assertThrows(IllegalStateException.class,
                () -> ledger.completeAttempt(attempt("pending", Outcome.SUCCESS, "0.01")));
    }

    @Test
    void unresolvedQueueUsesStableCursorAndExcludesConfirmedAttempts() {
        ledger.insert(attempt("pending", Outcome.PENDING, "0.40"));
        ledger.insert(attempt("success", Outcome.SUCCESS, "0.20"));
        ledger.insert(attempt("unknown", Outcome.UNKNOWN, "0.10"));
        var first = ledger.unresolvedAttempts(0, 1).getFirst();
        assertEquals("pending", first.get("request_id"));
        long cursor = ((Number) first.get("id")).longValue();
        var next = ledger.unresolvedAttempts(cursor, 1).getFirst();
        assertEquals("unknown", next.get("request_id"));
        assertTrue(ledger.unresolvedAttempts(((Number) next.get("id")).longValue(), 1).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> ledger.unresolvedAttempts(-1, 1));
        assertThrows(IllegalArgumentException.class, () -> ledger.unresolvedAttempts(0, 201));
    }

    private AttemptRecord attempt(String request, Outcome outcome, String cost) {
        return new AttemptRecord(request, null, 1, "ck-test", "finance", "test", "standard",
                "dashscope", "qwen-plus", "DOMESTIC", null, null, "test-fp", outcome,
                null, null, new TokenUsage(10, 0, 0, 5, 0), new BigDecimal(cost),
                outcome == Outcome.PENDING || outcome == Outcome.UNKNOWN, "CNY", "test-hash",
                0, day, clock.instant());
    }
}
