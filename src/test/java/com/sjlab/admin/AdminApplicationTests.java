package com.sjlab.admin;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/**
 * 컨텍스트 로딩 스모크 테스트.
 *
 * <p>DB 접속 정보와 ADMIN_USERNAMES 없이도 떠야 한다.
 */
@SpringBootTest(properties = {
        "eureka.client.enabled=false",
        "spring.cloud.discovery.enabled=false",
        "admin.datasource.url=",
        "admin.access.usernames="
})
@ActiveProfiles("test")
class AdminApplicationTests {

    @Test
    void contextLoads() {
    }
}
