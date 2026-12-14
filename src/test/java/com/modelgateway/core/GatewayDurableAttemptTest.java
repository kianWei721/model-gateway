package com.modelgateway.core;

import static org.junit.jupiter.api.Assertions.*;

import com.modelgateway.alert.AlertService;
import com.modelgateway.auth.ClientKey;
import com.modelgateway.billing.BudgetService;
import com.modelgateway.billing.RpmLimiter;
import com.modelgateway.catalog.Catalog;
import com.modelgateway.catalog.Protocol;
import com.modelgateway.catalog.UpstreamModel;
import com.modelgateway.ledger.LedgerRepository;
import com.modelgateway.ledger.AttemptRecord;
import com.modelgateway.providerkeys.ProviderKeyPool;
import com.modelgateway.providerkeys.ProviderKeyRepository;
import com.modelgateway.resilience.UpstreamGuards;
import com.modelgateway.routing.RoutePlanner;
import com.modelgateway.secrets.SecretCipher;
import com.modelgateway.support.TestConfigs;
import com.modelgateway.support.TestDatabase;
import com.modelgateway.upstream.PreparedCall;
import com.modelgateway.upstream.TokenUsage;
import com.modelgateway.upstream.UpstreamAdapter;
import com.modelgateway.upstream.UpstreamFailure;
import com.modelgateway.upstream.UpstreamResult;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class GatewayDurableAttemptTest {

    enum Fault { NONE, INTENT_WRITE, SETTLEMENT_WRITE }

    @Test
    void durableIntentExistsBeforeDispatchAndTerminalRowCannotBeRewritten() {
        verify(Fault.NONE);
    }

    @Test
    void failedIntentWriteNeverDispatches() {
        verify(Fault.INTENT_WRITE);
    }

    @Test
    void failedSettlementRetainsExposureAcrossBudgetReconstruction() {
        verify(Fault.SETTLEMENT_WRITE);
    }

    private void verify(Fault fault) {
        ZoneId billingZone = ZoneId.of("Asia/Shanghai");
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-21T02:00:00Z"));
        Clock clock = mutableClock(now, ZoneOffset.UTC);
        LocalDate reservationDay = LocalDate.of(2026, 10, 21);
        var jdbc = TestDatabase.migrated();
        var intent = new AtomicReference<AttemptRecord>();
        var terminal = new AtomicReference<AttemptRecord>();
        var calls = new AtomicInteger();
        var ledger = new LedgerRepository(jdbc) {
            @Override
            public void insert(AttemptRecord record) {
                if (fault == Fault.INTENT_WRITE) {
                    throw new DataAccessResourceFailureException("simulated insert failure");
                }
                super.insert(record);
                intent.set(record);
            }

            @Override
            public void completeAttempt(AttemptRecord record) {
                terminal.set(record);
                if (fault == Fault.SETTLEMENT_WRITE) {
                    throw new DataAccessResourceFailureException("simulated update failure");
                }
                super.completeAttempt(record);
            }
        };
        var alerts = new AlertService(List.of(), clock, Duration.ofMinutes(10));
        Map<String, Map<String, BigDecimal>> limits = Map.of("finance", Map.of("CNY", BigDecimal.ONE));
        var budgets = new BudgetService(limits, ledger, alerts, List.of(), clock, billingZone);
        var catalog = new Catalog(TestConfigs.standard("http://127.0.0.1:9"));
        var keys = new ProviderKeyPool(new ProviderKeyRepository(jdbc),
                new SecretCipher(TestConfigs.masterKeys(), "v1"), clock, Duration.ofMinutes(10));
        keys.add("dashscope", "synthetic-test-key");
        var mapper = JsonMapper.builder().build();

        UpstreamAdapter adapter = new UpstreamAdapter() {
            @Override
            public Protocol protocol() {
                return Protocol.OPENAI;
            }

            @Override
            public PreparedCall prepare(UpstreamModel model, ObjectNode request) {
                return new PreparedCall(model, request, 100);
            }

            @Override
            public UpstreamResult execute(PreparedCall call, String apiKey, Duration timeout) {
                calls.incrementAndGet();
                var row = ledger.attempts(intent.get().requestId()).getFirst();
                assertEquals("PENDING", row.get("outcome"));
                assertTrue(((BigDecimal) row.get("cost")).signum() > 0);
                return new UpstreamResult(mapper.createObjectNode(), call.model().model(),
                        new TokenUsage(20, 0, 0, 10, 0), false);
            }
        };

        var gateway = new GatewayService(new RoutePlanner(catalog), List.of(adapter),
                new UpstreamGuards(catalog, UpstreamGuards.defaultConfig()), keys, budgets,
                new RpmLimiter(clock), ledger, alerts, mapper, clock,
                Duration.ofSeconds(10), Duration.ofSeconds(5), 3);
        var key = new ClientKey("ck-test", "gk-test", "finance", "test", Set.of("standard"),
                false, 60, ClientKey.Status.ACTIVE, now.get());
        var request = mapper.createObjectNode();
        request.put("model", "standard");
        request.putArray("messages").addObject().put("role", "user").put("content", "hello");

        if (fault == Fault.INTENT_WRITE) {
            var failure = assertThrows(GatewayException.class, () -> gateway.complete(key, request, null, null));
            assertEquals("LEDGER_UNAVAILABLE", failure.code());
            assertEquals(0, calls.get());
            assertEquals(0, ledger.spent("finance", "CNY", reservationDay).signum());
            return;
        }

        if (fault == Fault.SETTLEMENT_WRITE) {
            var failure = assertThrows(GatewayException.class, () -> gateway.complete(key, request, null, null));
            assertEquals("BILLING_OUTCOME_UNKNOWN", failure.code());
            assertEquals(1, calls.get());
            assertEquals("PENDING", ledger.attempts(intent.get().requestId()).getFirst().get("outcome"));
            assertEquals(0, intent.get().cost().compareTo(ledger.spent("finance", "CNY", reservationDay)));
            assertEquals(0, intent.get().cost().compareTo((BigDecimal) budgets.snapshot("finance", "CNY").get("reserved")));
            var restarted = new BudgetService(limits, new LedgerRepository(jdbc), alerts, List.of(), clock, billingZone);
            assertEquals(0, intent.get().cost().compareTo((BigDecimal) restarted.snapshot("finance", "CNY").get("spent")));
            assertEquals(1, ledger.billableTotals("dashscope", reservationDay).get("qwen-plus").unknownAttempts());
            return;
        }

        assertDoesNotThrow(() -> gateway.complete(key, request, null, null));
        assertEquals(1, calls.get());
        var rows = ledger.attempts(intent.get().requestId());
        assertEquals(1, rows.size());
        assertEquals("SUCCESS", rows.getFirst().get("outcome"));
        assertEquals(0, terminal.get().cost().compareTo((BigDecimal) rows.getFirst().get("cost")));
        assertThrows(IllegalStateException.class, () -> ledger.completeAttempt(terminal.get()));
        assertThrows(DuplicateKeyException.class, () -> ledger.insert(intent.get()));
        assertEquals(0, terminal.get().cost().compareTo(ledger.spent("finance", "CNY", reservationDay)));
    }

    private static Clock mutableClock(AtomicReference<Instant> now, ZoneId zone) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return zone;
            }

            @Override
            public Clock withZone(ZoneId newZone) {
                return mutableClock(now, newZone);
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
    }
}
