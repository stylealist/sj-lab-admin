package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StaleCacheTest {

    /** 맡긴 일을 바로 돌리지 않고 모아 두는 일꾼 — 뒤에서 도는지 확인하려고 쓴다. */
    private static final class HeldExecutor implements Executor {
        final List<Runnable> held = new ArrayList<>();

        @Override
        public void execute(Runnable command) {
            held.add(command);
        }
    }

    @Test
    void freshValueIsReusedWithinTtl() {
        StaleCache<Integer> cache = new StaleCache<>("시험", 60_000L, 120_000L);
        AtomicInteger calls = new AtomicInteger();
        HeldExecutor executor = new HeldExecutor();
        assertEquals(1, cache.get(false, calls::incrementAndGet, executor));
        assertEquals(1, cache.get(false, calls::incrementAndGet, executor));
        assertEquals(1, calls.get());
        assertEquals(0, executor.held.size());
    }

    @Test
    void expiredValueIsServedAtOnceAndReloadedOnceInBackground() throws Exception {
        StaleCache<Integer> cache = new StaleCache<>("시험", 1L, 60_000L);
        AtomicInteger calls = new AtomicInteger();
        HeldExecutor executor = new HeldExecutor();
        assertEquals(1, cache.get(false, calls::incrementAndGet, executor));
        Thread.sleep(5);
        assertEquals(1, cache.get(false, calls::incrementAndGet, executor));
        assertEquals(1, cache.get(false, calls::incrementAndGet, executor));
        assertEquals(1, executor.held.size());
        executor.held.get(0).run();
        assertEquals(2, calls.get());
    }

    @Test
    void tooOldValueAndRefreshLoadInPlace() throws Exception {
        StaleCache<Integer> cache = new StaleCache<>("시험", 1L, 2L);
        AtomicInteger calls = new AtomicInteger();
        HeldExecutor executor = new HeldExecutor();
        assertEquals(1, cache.get(false, calls::incrementAndGet, executor));
        Thread.sleep(5);
        assertEquals(2, cache.get(false, calls::incrementAndGet, executor));
        assertEquals(3, cache.get(true, calls::incrementAndGet, executor));
        assertEquals(0, executor.held.size());
    }
}
