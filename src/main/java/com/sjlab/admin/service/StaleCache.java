package com.sjlab.admin.service;

import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 만료된 값도 잠깐은 먼저 주고 뒤에서 새로 읽는 저장 칸(2026-12-22).
 *
 * <p>서비스 상태(15초) · 배치 현황(60초)은 만료되면 다음 사람이 1~2초를 기다렸다. 이제는
 * <ul>
 *   <li>기한 안이면 담아 둔 값을 준다.</li>
 *   <li>기한을 넘었어도 {@code maxStaleMs} 안이면 담아 둔 값을 바로 주고, 뒤에서 한 번만 다시 계산한다.</li>
 *   <li>그보다 오래됐거나 처음이거나 새로 고침이면 그 자리에서 계산한다.</li>
 * </ul>
 * 오래 묵은 값을 보여 주지 않으려고 {@code maxStaleMs} 를 둔다(서비스 상태가 몇 시간 전 값이면 틀린 정보다).
 */
final class StaleCache<T> {

    private static final Logger log = LoggerFactory.getLogger(StaleCache.class);
    private static final long SLOW_LOAD_MS = 500;

    private final String name;
    private final long ttlMs;
    private final long maxStaleMs;
    private final AtomicBoolean refreshing = new AtomicBoolean(false);
    private final Object lock = new Object();

    private volatile T value;
    private volatile long at;

    StaleCache(String name, long ttlMs, long maxStaleMs) {
        this.name = name;
        this.ttlMs = ttlMs;
        this.maxStaleMs = maxStaleMs;
    }

    T get(boolean refresh, Supplier<T> loader, Executor background) {
        T current = value;
        long age = System.currentTimeMillis() - at;
        if (!refresh && current != null) {
            if (age < ttlMs) {
                return current;
            }
            if (age < maxStaleMs) {
                refreshInBackground(loader, background);
                return current;
            }
        }
        synchronized (lock) {
            // 기다리는 사이 다른 요청이 이미 새로 계산했으면 그 값을 쓴다.
            if (!refresh && value != null && System.currentTimeMillis() - at < ttlMs) {
                return value;
            }
            return load(loader);
        }
    }

    /** 기동 직후 미리 채워 둘 때 쓴다. 첫 사람이 기다리지 않게 한다. */
    void warm(Supplier<T> loader, Executor background) {
        refreshInBackground(loader, background);
    }

    private void refreshInBackground(Supplier<T> loader, Executor background) {
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        try {
            background.execute(() -> {
                try {
                    synchronized (lock) {
                        load(loader);
                    }
                } catch (Exception e) {
                    log.warn("{} 뒤에서 다시 읽기 실패: {}", name, e.getClass().getSimpleName());
                } finally {
                    refreshing.set(false);
                }
            });
        } catch (Exception e) {
            refreshing.set(false);
            log.warn("{} 뒤에서 다시 읽기를 시작하지 못함: {}", name, e.getClass().getSimpleName());
        }
    }

    private T load(Supplier<T> loader) {
        long started = System.currentTimeMillis();
        T fresh = loader.get();
        long took = System.currentTimeMillis() - started;
        // 느릴 때만 남긴다. 2분마다 다시 채우므로 늘 남기면 로그가 그것으로 찬다.
        if (took >= SLOW_LOAD_MS) {
            log.info("{} 채움 {}ms", name, took);
        } else {
            log.debug("{} 채움 {}ms", name, took);
        }
        value = fresh;
        at = System.currentTimeMillis();
        return fresh;
    }
}
