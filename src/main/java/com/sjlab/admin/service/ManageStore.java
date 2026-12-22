package com.sjlab.admin.service;

import com.sjlab.admin.config.AdminDataSourceConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 운영 작업(공지 · OpenAPI 계정 정책)용 DB 접속(2026-12-22 사용자 요청: "11,12번 먼저 진행해줘").
 *
 * <p>조회 풀(readOnly)과 접속 기록 풀({@link VisitRecorder})은 그대로 두고, 같은 접속 정보로
 * <b>작은 풀을 하나 더</b>(최대 2개) 연다. 이 풀이 쓰는 표는 두 개뿐이다.
 * <ul>
 *   <li>{@code admin.site_notice} — 넣기 · 고치기(지우지 않는다, use_yn 으로 내린다)</li>
 *   <li>{@code api.openapi_account_policy} — 넣기 · 고치기 · 지우기(지우기 = 기본값으로 되돌리기)</li>
 * </ul>
 * 표가 없거나 권한이 없으면 그 기능만 꺼진다(60초마다 다시 본다).
 */
@Component
public class ManageStore {

    public static final String NOTICE_TABLE = "admin.site_notice";
    public static final String POLICY_TABLE = "api.openapi_account_policy";

    private static final long RECHECK_MS = 60_000L;

    private final AdminDataSourceConfig config;
    private volatile JdbcTemplate jdbc;
    private volatile HikariDataSource dataSource;
    private final Map<String, Boolean> readyCache = new ConcurrentHashMap<>();
    private final Map<String, Long> checkedAt = new ConcurrentHashMap<>();

    public ManageStore(AdminDataSourceConfig config) {
        this.config = config;
    }

    /** 접속 정보가 없으면 null. */
    public JdbcTemplate jdbc() {
        JdbcTemplate current = jdbc;
        if (current != null) {
            return current;
        }
        String url = config.getUrl();
        if (url == null || url.isBlank()) {
            return null;
        }
        synchronized (this) {
            if (jdbc == null) {
                HikariDataSource ds = new HikariDataSource();
                ds.setJdbcUrl(url);
                ds.setUsername(config.getUsername());
                ds.setPassword(config.getPassword());
                ds.setPoolName("admin-manage-pool");
                ds.setMaximumPoolSize(2);
                ds.setMinimumIdle(0);
                ds.setReadOnly(false);
                ds.setConnectionTimeout(5_000);
                ds.setKeepaliveTime(120_000);
                ds.setMaxLifetime(600_000);
                ds.setValidationTimeout(3_000);
                dataSource = ds;
                jdbc = new JdbcTemplate(ds);
            }
            return jdbc;
        }
    }

    /**
     * 표가 있고 그 권한이 모두 있는지. 있다고 확인되면 다시 보지 않고, 없으면 60초마다 다시 본다.
     *
     * @param privileges 예: {@code "SELECT,INSERT,UPDATE"}
     */
    public boolean ready(String table, String privileges) {
        String key = table + "|" + privileges;
        long now = System.currentTimeMillis();
        Boolean cached = readyCache.get(key);
        if (cached != null && (cached || now - checkedAt.getOrDefault(key, 0L) < RECHECK_MS)) {
            return cached;
        }
        boolean ok = check(table, privileges);
        readyCache.put(key, ok);
        checkedAt.put(key, now);
        return ok;
    }

    /** 쓰다가 실패하면 부른다 — 표가 지워졌거나 권한이 빠졌을 수 있어 다음에 다시 본다. */
    public void forget(String table) {
        readyCache.keySet().removeIf(k -> k.startsWith(table + "|"));
    }

    private boolean check(String table, String privileges) {
        JdbcTemplate template = jdbc();
        if (template == null) {
            return false;
        }
        try {
            // 없는 표에 바로 has_table_privilege 를 부르면 오류라 to_regclass 를 먼저 본다.
            Boolean exists = template.queryForObject("select to_regclass(?) is not null", Boolean.class, table);
            if (!Boolean.TRUE.equals(exists)) {
                return false;
            }
            // 권한을 쉼표로 묶어 한 번에 물으면 "하나라도 있으면" 참이다 — 하나씩 본다.
            for (String privilege : privileges.split(",")) {
                Boolean ok = template.queryForObject(
                        "select has_table_privilege(current_user, ?, ?)", Boolean.class, table, privilege.trim());
                if (!Boolean.TRUE.equals(ok)) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    @PreDestroy
    void close() {
        HikariDataSource ds = dataSource;
        if (ds != null) {
            ds.close();
        }
    }
}
