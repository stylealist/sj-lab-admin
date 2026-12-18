package com.sjlab.admin.service;

import com.sjlab.admin.config.AdminDataSourceConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 사이트 접속 기록을 쌓는다(2026-12-18 사용자 지정: "사이트 전체적으로 접속한 횟수를 확인").
 *
 * <p><b>이 서비스에서 유일하게 DB 에 쓰는 곳이다.</b> 조회용 커넥션(readOnly)은 그대로 두고,
 * 같은 접속 정보로 <b>작은 쓰기 전용 풀</b>(최대 2개)을 따로 열어 {@code stats.site_visit} 에 INSERT 만 한다.
 * 수정 · 삭제는 하지 않는다(화면에서 지우는 기능은 2026-12-18 사용자 요청으로 없앴다 — 지울 일이 있으면
 * DB 담당자가 SQL 로 지운다).
 * sj-lab-estate 가 회원 기능만 별도 커넥션으로 쓰는 것과 같은 구조다.
 *
 * <p>아이디 · IP(2026-12-18 사용자 지정: "ip와 아이디 모두 남겨줘"): {@code username} · {@code client_ip}
 * 칸이 있으면 함께 적는다. 저절로 지우지 않는다. 칸이 없는 DB(옛 스크립트만 실행)에서는
 * 예전처럼 익명 값만 적는다. 둘러보기 화면에서는 {@link TourMasker#visits} 가 가린다.
 *
 * <p>방문자 수는 여전히 {@code visitor_key} 로 센다 — "그날만 쓰는 무작위 값 + 계정(로그인 화면은 IP)"
 * 의 SHA-256 이다. 아이디 · IP 를 지운 뒤에도 하루 방문자 집계가 그대로 남게 하려는 것이다.
 *
 * <p>기록은 화면의 부가 기능이라 <b>어떤 경우에도 예외를 밖으로 내보내지 않는다</b>(표가 없거나,
 * DB 가 멈췄거나, 너무 자주 불러도 조용히 버린다).
 */
@Service
public class VisitRecorder {

    private static final Logger log = LoggerFactory.getLogger(VisitRecorder.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final String TABLE = "stats.site_visit";

    /** 받을 수 있는 사이트. login 만 로그인 없이 받는다. */
    public static final Set<String> SITES = Set.of("hub", "map", "estate", "openapi", "admin", "login");
    public static final String LOGIN_SITE = "login";

    private static final long READY_RECHECK_MS = 60_000L;
    /** 같은 방문자(또는 IP)가 1분에 보낼 수 있는 기록 수. 넘으면 버린다(새로 고침 연타 · 장난 호출). */
    private static final int PER_MINUTE_LIMIT = 30;

    private final AdminDataSourceConfig config;
    private final SecureRandom random = new SecureRandom();

    private volatile JdbcTemplate writer;
    private volatile HikariDataSource writerDataSource;
    private volatile Boolean tableReady;
    private volatile long tableCheckedAt;
    private volatile Boolean identityReady;
    private volatile long identityCheckedAt;

    private volatile LocalDate saltDate;
    private volatile byte[] salt;

    private final Map<String, AtomicInteger> minuteCounts = new ConcurrentHashMap<>();
    private volatile long minuteWindow;

    private volatile long lastWarnAt;

    public VisitRecorder(AdminDataSourceConfig config) {
        this.config = config;
    }

    /**
     * 접속 한 건을 기록한다.
     *
     * @param site      사이트 이름({@link #SITES})
     * @param path      주소 경로(쿼리 · 해시는 버린다)
     * @param mobile    화면 폭 760px 이하
     * @param username  로그인한 계정(로그인 화면이면 null)
     * @param clientIp  접속한 곳의 IP(칸이 있으면 함께 적는다)
     * @return 실제로 기록했으면 true
     */
    public boolean record(String site, String path, boolean mobile, String username, String clientIp) {
        try {
            if (site == null || !SITES.contains(site)) {
                return false;
            }
            boolean signedIn = username != null && !username.isBlank();
            if (!signedIn && !LOGIN_SITE.equals(site)) {
                return false; // 로그인 화면 말고는 로그인한 사람만 센다
            }
            String identity = signedIn ? "u:" + username : "ip:" + (clientIp == null ? "" : clientIp);
            String visitorKey = visitorKey(identity);
            if (!withinLimit(visitorKey)) {
                return false;
            }
            JdbcTemplate jdbc = writer();
            if (jdbc == null || !tableReady(jdbc)) {
                return false;
            }
            if (identityReady(jdbc)) {
                jdbc.update("insert into " + TABLE
                                + " (site, path, visitor_key, signed_in, is_mobile, username, client_ip)"
                                + " values (?, ?, ?, ?, ?, ?, ?)",
                        site, cleanPath(path), visitorKey, signedIn, mobile,
                        signedIn ? clip(username, 100) : null, clip(cleanIp(clientIp), 64));
            } else {
                jdbc.update("insert into " + TABLE + " (site, path, visitor_key, signed_in, is_mobile) values (?, ?, ?, ?, ?)",
                        site, cleanPath(path), visitorKey, signedIn, mobile);
            }
            return true;
        } catch (Exception e) {
            warnOnce("접속 기록 실패: " + e.getClass().getSimpleName());
            tableReady = null; // 표가 지워졌거나 권한이 빠졌을 수 있다 — 다음에 다시 확인
            identityReady = null;
            return false;
        }
    }

    /** IP 값만 남긴다(포트 · 공백 · 대괄호 제거). 모양이 이상하면 null. */
    static String cleanIp(String raw) {
        if (raw == null) {
            return null;
        }
        String ip = raw.trim();
        if (ip.startsWith("[") && ip.contains("]")) {
            ip = ip.substring(1, ip.indexOf(']')); // [IPv6]:port
        } else if (ip.indexOf(':') > 0 && ip.indexOf(':') == ip.lastIndexOf(':')) {
            ip = ip.substring(0, ip.indexOf(':')); // IPv4:port
        }
        if (ip.isEmpty() || !ip.matches("[0-9A-Fa-f:.]+")) {
            return null;
        }
        return ip;
    }

    /** 내 접속 가르기용 — 저장할 때와 같은 모양으로 맞춘다. */
    public static String cleanIpForCompare(String raw) {
        return cleanIp(raw);
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() > max ? value.substring(0, max) : value;
    }

    /** username · client_ip 칸이 둘 다 있는지(없으면 60초마다 다시 본다). */
    private boolean identityReady(JdbcTemplate jdbc) {
        long now = System.currentTimeMillis();
        Boolean cached = identityReady;
        if (cached != null && (cached || now - identityCheckedAt < READY_RECHECK_MS)) {
            return cached;
        }
        boolean ready;
        try {
            Integer cols = jdbc.queryForObject(
                    "select count(*) from information_schema.columns"
                            + " where table_schema = 'stats' and table_name = 'site_visit'"
                            + " and column_name in ('username', 'client_ip')",
                    Integer.class);
            ready = cols != null && cols == 2;
        } catch (Exception e) {
            ready = false;
        }
        identityReady = ready;
        identityCheckedAt = now;
        return ready;
    }

    /** 표가 있고 INSERT 권한이 있는지(60초 기억). */
    public boolean isReady() {
        try {
            JdbcTemplate jdbc = writer();
            return jdbc != null && tableReady(jdbc);
        } catch (Exception e) {
            return false;
        }
    }

    static String cleanPath(String path) {
        if (path == null) {
            return null;
        }
        String p = path;
        int cut = p.indexOf('?');
        if (cut >= 0) {
            p = p.substring(0, cut);
        }
        cut = p.indexOf('#');
        if (cut >= 0) {
            p = p.substring(0, cut);
        }
        p = p.trim();
        if (p.isEmpty()) {
            return "/";
        }
        return p.length() > 200 ? p.substring(0, 200) : p;
    }

    String visitorKey(String identity) {
        LocalDate today = LocalDate.now(KST);
        byte[] daySalt;
        synchronized (this) {
            if (salt == null || !today.equals(saltDate)) {
                byte[] fresh = new byte[32];
                random.nextBytes(fresh);
                salt = fresh;
                saltDate = today;
            }
            daySalt = salt;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(daySalt);
            digest.update(identity.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 을 쓸 수 없습니다", e);
        }
    }

    boolean withinLimit(String key) {
        long window = System.currentTimeMillis() / 60_000L;
        if (window != minuteWindow) {
            minuteCounts.clear();
            minuteWindow = window;
        }
        if (minuteCounts.size() > 10_000) {
            return false; // 키가 터무니없이 늘면 받지 않는다(메모리 보호)
        }
        return minuteCounts.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet() <= PER_MINUTE_LIMIT;
    }

    private boolean tableReady(JdbcTemplate jdbc) {
        long now = System.currentTimeMillis();
        Boolean cached = tableReady;
        if (cached != null && (cached || now - tableCheckedAt < READY_RECHECK_MS)) {
            return cached;
        }
        boolean ready;
        try {
            Boolean ok = jdbc.queryForObject(
                    "select case when to_regclass(?) is not null"
                            + " then has_table_privilege(current_user, ?, 'INSERT') else false end",
                    Boolean.class, TABLE, TABLE);
            ready = Boolean.TRUE.equals(ok);
        } catch (Exception e) {
            ready = false;
        }
        tableReady = ready;
        tableCheckedAt = now;
        return ready;
    }

    private JdbcTemplate writer() {
        JdbcTemplate current = writer;
        if (current != null) {
            return current;
        }
        String url = config.getUrl();
        if (url == null || url.isBlank()) {
            return null;
        }
        synchronized (this) {
            if (writer == null) {
                HikariDataSource ds = new HikariDataSource();
                ds.setJdbcUrl(url);
                ds.setUsername(config.getUsername());
                ds.setPassword(config.getPassword());
                ds.setPoolName("admin-visit-pool");
                ds.setMaximumPoolSize(2);
                ds.setMinimumIdle(0);
                ds.setReadOnly(false);
                ds.setConnectionTimeout(5_000);
                ds.setKeepaliveTime(120_000);
                ds.setMaxLifetime(600_000);
                ds.setValidationTimeout(3_000);
                writerDataSource = ds;
                writer = new JdbcTemplate(ds);
            }
            return writer;
        }
    }

    private void warnOnce(String message) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAt > 60_000L) {
            lastWarnAt = now;
            log.warn(message);
        }
    }

    @PreDestroy
    void close() {
        HikariDataSource ds = writerDataSource;
        if (ds != null) {
            ds.close();
        }
    }
}
