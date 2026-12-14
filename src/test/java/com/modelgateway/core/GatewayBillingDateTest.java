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
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class GatewayBillingDateTest {

    @Test
    void successfulAttemptBelongsToItsReservationDay() {
        verifyMidnight(false);
    }

    @Test
    void unknownAttemptBelongsToItsReservationDay() {
        verifyMidnight(true);
    }

    private void verifyMidnight(boolean unknown) {
        ZoneId billingZone = ZoneId.of("Asia/Shanghai");
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-10-21T15:59:59Z"));
        Clock clock = mutableClock(now, ZoneOffset.UTC);
        LocalDate reservationDay = LocalDate.of(2026, 10, 21);
        var jdbc = TestDatabase.migrated();
        var ledger = new LedgerRepository(jdbc);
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
                now.updateAndGet(value -> value.plusSeconds(2));
                if (unknown) {
                    throw new UpstreamFailure(UpstreamFailure.Kind.READ_TIMEOUT, null, "test timeout");
                }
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

        if (unknown) {
            assertThrows(GatewayException.class, () -> gateway.complete(key, request, null, null));
        } else {
            assertDoesNotThrow(() -> gateway.complete(key, request, null, null));
        }

        assertEquals(reservationDay.plusDays(1), budgets.today());
        assertTrue(ledger.spent("finance", "CNY", reservationDay).signum() > 0);
        assertEquals(0, ledger.spent("finance", "CNY", reservationDay.plusDays(1)).signum());
        assertEquals(0, ((BigDecimal) budgets.snapshot("finance", "CNY").get("spent")).signum());

        var restarted = new BudgetService(limits, ledger, alerts, List.of(), clock, billingZone);
        assertEquals(0, ((BigDecimal) restarted.snapshot("finance", "CNY").get("spent")).signum());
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
