package com.sjlab.admin.config;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 관리자 조회용 DB 접속.
 *
 * <p>접속 정보({@code ADMIN_DB_URL})가 없으면 DataSource 를 만들지 않고 서비스가 정상 기동한다.
 * 커넥션은 <b>읽기 전용(readOnly)</b>으로 열어 실수로 쓰기 SQL 이 실행되는 것을 원천 차단한다.
 */
@Configuration
@ConfigurationProperties(prefix = "admin.datasource")
public class AdminDataSourceConfig {

    private String url = "";
    private String username = "";
    private String password = "";
    private int poolSize = 6;

    @Bean
    @ConditionalOnExpression("'${admin.datasource.url:}' != ''")
    public DataSource adminDataSource() {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername(username);
        dataSource.setPassword(password);
        dataSource.setMaximumPoolSize(poolSize);
        dataSource.setPoolName("admin-pool");
        dataSource.setReadOnly(true);
        dataSource.setConnectionTimeout(8_000);
        // NodePort 원격 DB 의 유휴 연결 끊김 방지 (sj-lab-estate 와 동일 설정)
        dataSource.setKeepaliveTime(120_000);
        dataSource.setMaxLifetime(600_000);
        dataSource.setValidationTimeout(3_000);
        return dataSource;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getUsername() {
        return username;
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public int getPoolSize() {
        return poolSize;
    }

    public void setPoolSize(int poolSize) {
        this.poolSize = poolSize;
    }
}
