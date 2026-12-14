package com.modelgateway.alert;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class AlertServiceTest {

    @Test
    void concurrentAlertsWithSameKeyArePublishedOnce() throws Exception {
        var published = new CopyOnWriteArrayList<Alert>();
        var clock = Clock.fixed(Instant.parse("2026-10-21T02:00:00Z"), ZoneOffset.UTC);
        var service = new AlertService(List.of(published::add), clock, Duration.ofMinutes(10));
        var start = new CountDownLatch(1);
        var results = new ArrayList<Future<?>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 64; i++) {
                results.add(executor.submit(() -> {
                    start.await();
                    service.raise("shared", Alert.Severity.WARNING, "TEST", "test", Map.of());
                    return null;
                }));
            }
            start.countDown();
            for (var result : results) {
                result.get();
            }
        }
        assertEquals(1, published.size());
        assertEquals(1, service.recent().size());
        service.raise("other", Alert.Severity.WARNING, "TEST", "other", Map.of());
        assertEquals(2, published.size());
    }
}
