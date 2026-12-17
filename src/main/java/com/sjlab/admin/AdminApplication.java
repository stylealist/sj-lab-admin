package com.sjlab.admin;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * sj-lab 관리자 페이지 조회 서비스.
 *
 * <p>서비스 상태, 회원 현황, OpenAPI 사용량, 배치 적재 현황을 <b>읽기 전용</b>으로 집계한다.
 * 게이트웨이가 {@code /admin/**} 를 이 서비스로 넘겨 주고, context-path 도 {@code /admin} 이다.
 *
 * <p>DataSource 는 {@code AdminDataSourceConfig} 가 접속 정보가 있을 때만 만든다 — DB 접속 정보가
 * 없어도 서비스 자체는 기동해 {@code /admin/status} 와 서비스 상태판이 응답하도록 한다.
 */
@SpringBootApplication(exclude = {
        DataSourceAutoConfiguration.class,
        DataSourceTransactionManagerAutoConfiguration.class
})
@EnableDiscoveryClient
public class AdminApplication {

    public static void main(String[] args) {
        SpringApplication.run(AdminApplication.class, args);
    }
}
