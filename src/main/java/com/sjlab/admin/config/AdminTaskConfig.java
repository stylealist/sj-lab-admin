package com.sjlab.admin.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * 화면 응답을 빠르게 하려고 조회를 나눠 돌리는 일꾼들(2026-12-22).
 *
 * <p>둘로 나눈다. {@code adminQueryExecutor} 는 대시보드의 다섯 묶음 · 배치 표별 조회처럼 서로 기다리지 않는
 * 짧은 조회만 돌린다. {@code adminRefreshExecutor} 는 담아 둔 값이 만료됐을 때 뒤에서 다시 계산하는 일 하나만
 * 돌린다. 다시 계산하는 일은 조회 일꾼을 기다리므로 같은 일꾼 묶음에 두면 서로를 기다리다 멈출 수 있다.
 *
 * <p>조회 일꾼 수(4)는 DB 커넥션 풀(기본 6)보다 작게 둔다. 요청 스레드가 쓸 커넥션이 남아야 한다.
 *
 * <p>{@code @EnableScheduling} 은 담아 둔 값을 주기적으로 다시 채우는 {@code AdminWarmup} 용이다.
 * 그 일정은 일을 맡기기만 하고 기다리지 않는다.
 */
@Configuration
@EnableScheduling
public class AdminTaskConfig {

    @Bean(name = "adminQueryExecutor", destroyMethod = "shutdownNow")
    public ExecutorService adminQueryExecutor() {
        return Executors.newFixedThreadPool(4, named("admin-query-"));
    }

    @Bean(name = "adminRefreshExecutor", destroyMethod = "shutdownNow")
    public ExecutorService adminRefreshExecutor() {
        return Executors.newSingleThreadExecutor(named("admin-refresh-"));
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger seq = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }
}
