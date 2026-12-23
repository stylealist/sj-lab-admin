package com.sjlab.admin.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * DB 상태판(2026-12-23 사용자 요청: 관리자 후보 1번 "DB 상태판").
 *
 * <p>DB 크기 · 표별 용량 · 연결 수 · 지금 도는 쿼리 · 잠금 대기 · 캐시 적중률을 한 번에 읽는다. 조회만 한다.
 *
 * <ul>
 *   <li><b>크기는 통계로 어림한다</b>({@code pg_class.relpages} × 블록 크기). 실제 파일 크기
 *       ({@code pg_total_relation_size})를 표마다 재면 운영 DB 에서 60초가 걸렸다(2026-12-23 실측,
 *       18GB). 어림값은 1초 안쪽이고 실제와 2% 안쪽으로 맞았다(18.4GB / 18.8GB). 응답에 {@code estimated:true}.</li>
 *   <li><b>다른 계정의 쿼리는 권한이 있어야 보인다.</b> 서비스 계정에 {@code pg_read_all_stats} 가 없으면
 *       {@code pg_stat_activity} 에서 다른 계정 줄의 상태 · 쿼리 · 시각이 비어 온다(계정 이름 · 프로그램 이름만 보인다).
 *       그래서 연결 수는 계정별로 다 세고, 상태 · 쿼리는 {@code activity_scope} 로 범위를 알린다
 *       (권한 스크립트 {@code sj-lab/db/admin/admin_grant_read_all_stats.sql}, 실행은 DB 담당자).</li>
 *   <li>느린 쿼리 순위는 {@code pg_stat_statements} 확장이 있어야 해서 여기서는 있는지만 알린다.</li>
 * </ul>
 */
@Service
public class DbHealthService {

    private static final Logger log = LoggerFactory.getLogger(DbHealthService.class);
    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));

    /** 표 목록은 큰 순서로 이만큼만 내보낸다(나머지는 스키마 합계에 들어간다). */
    static final int TOP_TABLES = 15;
    /** 지금 도는 쿼리는 오래된 순으로 이만큼. */
    static final int ACTIVITY_LIMIT = 20;
    /** 쿼리 글은 앞부분만 보낸다. */
    static final int QUERY_TEXT_MAX = 300;
    /** 조각 하나가 기다리는 상한(초). */
    static final int QUERY_TIMEOUT_SEC = 15;

    static final double CONN_WARN_PCT = 80.0;
    static final double CONN_DANGER_PCT = 90.0;
    static final double CACHE_WARN_PCT = 95.0;
    static final double LONG_QUERY_SEC = 60.0;
    static final double IDLE_TX_SEC = 300.0;
    static final double DEAD_WARN_PCT = 20.0;
    static final long DEAD_WARN_MIN_ROWS = 10_000L;

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final Executor refreshExecutor;

    /** 연결 수는 자주 바뀌므로 30초만 담아 둔다. 만료 뒤 5분까지는 담아 둔 값을 먼저 주고 뒤에서 다시 읽는다. */
    private final StaleCache<Map<String, Object>> cache = new StaleCache<>("DB 상태판", 30_000L, 5 * 60_000L);

    public DbHealthService(
            ObjectProvider<DataSource> dataSourceProvider,
            @Qualifier("adminRefreshExecutor") Executor refreshExecutor) {
        this.dataSourceProvider = dataSourceProvider;
        this.refreshExecutor = refreshExecutor;
    }

    public Map<String, Object> getHealth(boolean refresh) {
        if (dataSourceProvider.getIfAvailable() == null) {
            return load();
        }
        return cache.get(refresh, this::load, refreshExecutor);
    }

    /** 기동 직후와 2분마다 뒤에서 미리 읽어 둔다({@link AdminWarmup}). */
    public void warm() {
        if (dataSourceProvider.getIfAvailable() != null) {
            cache.warm(this::load, refreshExecutor);
        }
    }

    private Map<String, Object> load() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked_at", KST_FMT.format(Instant.now()));
        DataSource ds = dataSourceProvider.getIfAvailable();
        if (ds == null) {
            result.put("ready", false);
            result.put("reason", "NOT_CONFIGURED");
            result.put("message", "DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
            return result;
        }
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.setQueryTimeout(QUERY_TIMEOUT_SEC);
        // 조각마다 따로 읽는다. 이 화면은 DB 가 느릴 때 가장 쓸모 있는데, 한 조각이 시간을 넘겼다고
        // 통째로 실패하면 정작 그때 아무것도 못 본다(2026-12-23 실제로 DB 가 느려 15초를 넘겼다).
        // 연결 · 지금 도는 쿼리를 먼저 읽는다 — 느릴 때 가장 먼저 봐야 할 것이다.
        List<String> failed = new ArrayList<>();
        List<Map<String, Object>> conns = part(failed, "연결", () -> jdbc.queryForList(CONNECTIONS_SQL), List.of());
        List<Map<String, Object>> activity = part(failed, "지금 도는 쿼리",
                () -> jdbc.queryForList(ACTIVITY_SQL, QUERY_TEXT_MAX, ACTIVITY_LIMIT), List.of());
        Map<String, Object> server = part(failed, "서버 · 누적 통계", () -> jdbc.queryForMap(SERVER_SQL), Map.of());
        List<Map<String, Object>> tables = part(failed, "표별 크기", () -> jdbc.queryForList(TABLES_SQL), List.of());
        List<String> extensions = part(failed, "확장",
                () -> jdbc.queryForList("select extname from pg_extension order by extname", String.class), List.of());
        if (failed.size() == 5) {
            result.put("ready", false);
            result.put("reason", "QUERY_FAILED");
            result.put("message", "DB 상태를 읽지 못했습니다. DB 가 응답하지 않거나 매우 느립니다.");
            return result;
        }
        fill(result, server, tables, conns, activity, extensions);
        result.put("failed_parts", failed);
        if (!failed.isEmpty()) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> alerts = (List<Map<String, Object>>) result.get("alerts");
            alerts.add(0, alert("warn", "일부를 읽지 못했습니다(" + String.join(" · ", failed)
                    + "). DB 가 " + QUERY_TIMEOUT_SEC + "초 안에 답하지 않았습니다."));
        }
        result.put("ready", true);
        return result;
    }

    private static <T> T part(List<String> failed, String name, java.util.function.Supplier<T> query, T fallback) {
        try {
            return query.get();
        } catch (Exception e) {
            failed.add(name);
            log.warn("DB 상태판 {} 조회 실패: {}", name, rootMessage(e));
            return fallback;
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m.lines().findFirst().orElse(""));
    }

    /** 쿼리 결과를 응답 모양으로 옮긴다. DB 없이 시험할 수 있게 따로 둔다. */
    static void fill(
            Map<String, Object> result,
            Map<String, Object> server,
            List<Map<String, Object>> tables,
            List<Map<String, Object>> conns,
            List<Map<String, Object>> activity,
            List<String> extensions) {
        List<Map<String, Object>> alerts = new ArrayList<>();
        boolean canReadAll = Boolean.TRUE.equals(server.get("can_read_all"));

        // 서버
        Map<String, Object> srv = new LinkedHashMap<>();
        srv.put("version", server.get("version"));
        srv.put("started_at", fmt(server.get("started_at")));
        srv.put("uptime_hours", server.get("uptime_sec") == null ? null : round1(num(server.get("uptime_sec")) / 3600.0));
        srv.put("database", server.get("database"));
        result.put("server", srv);

        // 크기: 표 + TOAST + 색인을 표마다 더하고 스키마로 묶는다.
        Map<String, Map<String, Object>> schemas = new LinkedHashMap<>();
        List<Map<String, Object>> top = new ArrayList<>();
        int deadWarn = 0;
        for (Map<String, Object> t : tables) {
            String schema = String.valueOf(t.get("schema_name"));
            long total = lng(t.get("total_bytes"));
            Map<String, Object> s = schemas.computeIfAbsent(schema, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("schema_name", k);
                m.put("total_bytes", 0L);
                m.put("table_count", 0);
                m.put("est_rows", 0L);
                return m;
            });
            s.put("total_bytes", lng(s.get("total_bytes")) + total);
            s.put("table_count", ((Integer) s.get("table_count")) + 1);
            long rows = Math.max(0L, lng(t.get("est_rows")));
            s.put("est_rows", lng(s.get("est_rows")) + rows);

            long live = lng(t.get("live_rows"));
            long dead = lng(t.get("dead_rows"));
            Double deadPct = live + dead > 0 ? round1(100.0 * dead / (live + dead)) : null;
            boolean bloated = deadPct != null && deadPct >= DEAD_WARN_PCT && dead >= DEAD_WARN_MIN_ROWS;
            if (bloated) {
                deadWarn++;
            }
            if (top.size() < TOP_TABLES) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("schema_name", schema);
                row.put("table_name", t.get("table_name"));
                row.put("est_rows", t.get("est_rows") == null || lng(t.get("est_rows")) < 0 ? null : lng(t.get("est_rows")));
                row.put("total_bytes", total);
                row.put("table_bytes", lng(t.get("table_bytes")));
                row.put("index_bytes", lng(t.get("index_bytes")));
                row.put("toast_bytes", lng(t.get("toast_bytes")));
                row.put("dead_rows", dead);
                row.put("dead_pct", deadPct);
                row.put("needs_vacuum", bloated);
                row.put("last_vacuum_at", fmt(t.get("last_vacuum_at")));
                row.put("last_analyze_at", fmt(t.get("last_analyze_at")));
                top.add(row);
            }
        }
        List<Map<String, Object>> schemaList = new ArrayList<>(schemas.values());
        schemaList.sort((a, b) -> Long.compare(lng(b.get("total_bytes")), lng(a.get("total_bytes"))));
        Map<String, Object> size = new LinkedHashMap<>();
        size.put("total_bytes", server.get("est_db_bytes") == null ? null : lng(server.get("est_db_bytes")));
        size.put("estimated", true);
        size.put("table_count", tables.size());
        size.put("schemas", schemaList);
        result.put("size", size);
        result.put("tables", top);
        if (deadWarn > 0) {
            alerts.add(alert("warn", "지워진 줄이 많이 남은 표가 " + deadWarn + "개 있습니다(정리(VACUUM) 대기 20% 이상)."));
        }

        // 연결
        int maxConn = (int) lng(server.get("max_connections"));
        int reserved = (int) lng(server.get("reserved_connections"));
        int clients = 0;
        int system = 0;
        Map<String, Map<String, Object>> byAccount = new LinkedHashMap<>();
        Map<String, Integer> byState = new LinkedHashMap<>();
        int unknownState = 0;
        for (Map<String, Object> c : conns) {
            int n = (int) lng(c.get("cnt"));
            Object user = c.get("usename");
            if (user == null) {
                system += n;
                continue;
            }
            clients += n;
            String app = c.get("application_name") == null ? "" : String.valueOf(c.get("application_name"));
            String key = user + "\u0000" + app;
            Map<String, Object> a = byAccount.computeIfAbsent(key, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("usename", String.valueOf(user));
                m.put("application_name", app);
                m.put("app_kind", appKind(app));
                m.put("count", 0);
                m.put("is_self", Boolean.TRUE.equals(c.get("is_self")));
                return m;
            });
            a.put("count", ((Integer) a.get("count")) + n);
            Object state = c.get("state");
            if (state == null) {
                unknownState += n;
            } else {
                byState.merge(String.valueOf(state), n, Integer::sum);
            }
        }
        List<Map<String, Object>> accounts = new ArrayList<>(byAccount.values());
        accounts.sort((a, b) -> Integer.compare((Integer) b.get("count"), (Integer) a.get("count")));
        List<Map<String, Object>> states = new ArrayList<>();
        byState.forEach((k, v) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", k);
            m.put("count", v);
            states.add(m);
        });
        if (unknownState > 0) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", "unknown");
            m.put("count", unknownState);
            states.add(m);
        }
        // 서버 정보를 못 읽었으면 최대 연결 수를 모른다. 그때는 비율 · 경고를 내지 않는다.
        Integer usable = maxConn > 0 ? Math.max(1, maxConn - reserved) : null;
        Double usedPct = usable == null ? null : round1(100.0 * clients / usable);
        Map<String, Object> connections = new LinkedHashMap<>();
        connections.put("max_connections", maxConn > 0 ? maxConn : null);
        connections.put("reserved_connections", maxConn > 0 ? reserved : null);
        connections.put("usable_connections", usable);
        connections.put("used", clients);
        connections.put("system_processes", system);
        connections.put("used_pct", usedPct);
        connections.put("by_account", accounts);
        connections.put("by_state", states);
        result.put("connections", connections);
        if (usedPct == null) {
            // 최대 연결 수를 모르면 판단하지 않는다.
        } else if (usedPct >= CONN_DANGER_PCT) {
            alerts.add(alert("danger", "연결이 거의 찼습니다(" + clients + " / " + usable + "). 새 연결이 거절될 수 있습니다."));
        } else if (usedPct >= CONN_WARN_PCT) {
            alerts.add(alert("warn", "연결이 많습니다(" + clients + " / " + usable + "). 서비스 연결 풀 크기를 확인해 주세요."));
        }

        // 지금 도는 쿼리
        List<Map<String, Object>> items = new ArrayList<>();
        int lockWaits = 0;
        int longRunning = 0;
        int idleTx = 0;
        for (Map<String, Object> r : activity) {
            Map<String, Object> m = new LinkedHashMap<>();
            String state = r.get("state") == null ? null : String.valueOf(r.get("state"));
            double secs = num(r.get("running_sec"));
            double xact = num(r.get("xact_sec"));
            boolean blocked = lng(r.get("blocked_by")) > 0;
            String app = r.get("application_name") == null ? "" : String.valueOf(r.get("application_name"));
            m.put("pid", r.get("pid"));
            m.put("usename", r.get("usename"));
            m.put("application_name", app);
            m.put("app_kind", appKind(app));
            m.put("state", state);
            m.put("wait_event_type", r.get("wait_event_type"));
            m.put("wait_event", r.get("wait_event"));
            m.put("running_sec", round1(secs));
            m.put("xact_sec", round1(xact));
            m.put("blocked", blocked);
            m.put("query", r.get("query"));
            items.add(m);
            if (blocked || "Lock".equals(String.valueOf(r.get("wait_event_type")))) {
                lockWaits++;
            }
            if ("active".equals(state) && secs >= LONG_QUERY_SEC) {
                longRunning++;
            }
            if (state != null && state.startsWith("idle in transaction") && xact >= IDLE_TX_SEC) {
                idleTx++;
            }
        }
        Map<String, Object> act = new LinkedHashMap<>();
        act.put("scope", canReadAll ? "all" : "own");
        act.put("items", items);
        act.put("lock_waits", lockWaits);
        act.put("long_running", longRunning);
        act.put("idle_in_transaction", idleTx);
        result.put("activity", act);
        if (lockWaits > 0) {
            alerts.add(alert("warn", "잠금을 기다리는 쿼리가 " + lockWaits + "개 있습니다."));
        }
        if (longRunning > 0) {
            alerts.add(alert("warn", "1분 넘게 도는 쿼리가 " + longRunning + "개 있습니다."));
        }
        if (idleTx > 0) {
            alerts.add(alert("warn", "트랜잭션을 연 채 5분 넘게 멈춘 연결이 " + idleTx + "개 있습니다(잠금을 쥐고 있을 수 있습니다)."));
        }

        // 누적 통계(마지막 초기화 이후)
        long hit = lng(server.get("blks_hit"));
        long read = lng(server.get("blks_read"));
        long commit = lng(server.get("xact_commit"));
        long rollback = lng(server.get("xact_rollback"));
        Double hitPct = hit + read > 0 ? round2(100.0 * hit / (hit + read)) : null;
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("cache_hit_pct", hitPct);
        stats.put("commits", commit);
        stats.put("rollbacks", rollback);
        stats.put("rollback_pct", commit + rollback > 0 ? round2(100.0 * rollback / (commit + rollback)) : null);
        stats.put("deadlocks", lng(server.get("deadlocks")));
        stats.put("temp_files", lng(server.get("temp_files")));
        stats.put("temp_bytes", lng(server.get("temp_bytes")));
        stats.put("stats_reset_at", fmt(server.get("stats_reset")));
        result.put("stats", stats);
        if (hitPct != null && hitPct < CACHE_WARN_PCT) {
            alerts.add(alert("warn", "캐시 적중률이 " + hitPct + "% 입니다. 디스크에서 읽는 일이 많습니다."));
        }

        result.put("extensions", extensions);
        result.put("slow_query_ready", extensions.contains("pg_stat_statements"));
        result.put("can_read_all_stats", canReadAll);
        result.put("alerts", alerts);
    }

    /** 프로그램 이름을 종류로 묶는다. 둘러보기에서는 이름 대신 이 값만 보인다. */
    static String appKind(String app) {
        if (app == null || app.isBlank()) {
            return "이름 없음";
        }
        String a = app.toLowerCase();
        if (a.contains("jdbc")) {
            return "서버(JDBC)";
        }
        if (a.contains("dbeaver") || a.contains("pgadmin") || a.contains("datagrip") || a.contains("psql")) {
            return "DB 도구";
        }
        if (a.contains("python") || a.contains("psycopg") || a.contains("asyncpg")) {
            return "파이썬";
        }
        if (a.contains("node") || a.contains("pg-")) {
            return "Node";
        }
        return "기타";
    }

    private static Map<String, Object> alert(String level, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("message", message);
        return m;
    }

    private static String fmt(Object v) {
        if (v instanceof Timestamp ts) {
            return KST_FMT.format(ts.toInstant());
        }
        if (v instanceof java.time.OffsetDateTime odt) {
            return KST_FMT.format(odt.toInstant());
        }
        return v == null ? null : String.valueOf(v);
    }

    private static long lng(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        if (v == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static double num(Object v) {
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        return 0.0;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    /** 서버 · 누적 통계 · 크기 어림 · 권한. 모두 카탈로그 · 통계 뷰라 빠르다. */
    static final String SERVER_SQL = """
            select current_setting('server_version') as version,
                   current_database() as database,
                   pg_postmaster_start_time() as started_at,
                   extract(epoch from now() - pg_postmaster_start_time()) as uptime_sec,
                   current_setting('max_connections')::int as max_connections,
                   current_setting('superuser_reserved_connections')::int as reserved_connections,
                   (select sum(relpages)::bigint * current_setting('block_size')::bigint from pg_class) as est_db_bytes,
                   d.xact_commit, d.xact_rollback, d.blks_hit, d.blks_read, d.deadlocks,
                   d.temp_files, d.temp_bytes, d.stats_reset,
                   pg_has_role(current_user, 'pg_read_all_stats', 'USAGE') as can_read_all
              from pg_stat_database d
             where d.datname = current_database()
            """;

    /**
     * 표별 크기 어림(표 + TOAST + 색인 페이지 수 × 블록 크기)과 정리(VACUUM) 상태.
     * pg_total_relation_size 를 쓰지 않는다 — 파일을 하나하나 재서 운영 DB 에서 60초가 걸렸다.
     */
    static final String TABLES_SQL = """
            select n.nspname as schema_name,
                   c.relname as table_name,
                   c.reltuples::bigint as est_rows,
                   c.relpages::bigint * current_setting('block_size')::bigint as table_bytes,
                   coalesce(t.relpages, 0)::bigint * current_setting('block_size')::bigint as toast_bytes,
                   coalesce(ix.pages, 0)::bigint * current_setting('block_size')::bigint as index_bytes,
                   (c.relpages + coalesce(t.relpages, 0) + coalesce(ix.pages, 0))::bigint
                       * current_setting('block_size')::bigint as total_bytes,
                   s.n_live_tup as live_rows,
                   s.n_dead_tup as dead_rows,
                   greatest(s.last_vacuum, s.last_autovacuum) as last_vacuum_at,
                   greatest(s.last_analyze, s.last_autoanalyze) as last_analyze_at
              from pg_class c
              join pg_namespace n on n.oid = c.relnamespace
              left join pg_class t on t.oid = c.reltoastrelid
              left join (select x.indrelid, sum(i.relpages) as pages
                           from pg_index x join pg_class i on i.oid = x.indexrelid
                          group by x.indrelid) ix on ix.indrelid = c.oid
              left join pg_stat_all_tables s on s.relid = c.oid
             where c.relkind in ('r', 'm', 'p')
               and n.nspname not in ('pg_catalog', 'information_schema')
               and n.nspname not like 'pg_toast%'
               and n.nspname not like 'pg_temp%'
             order by total_bytes desc, n.nspname, c.relname
            """;

    /** 연결을 계정 · 프로그램 · 상태로 센다. 권한이 없으면 다른 계정의 상태는 null 로 온다. */
    static final String CONNECTIONS_SQL = """
            select usename, application_name, state, (usename = current_user) as is_self, count(*) as cnt
              from pg_stat_activity
             where pid <> pg_backend_pid()
             group by usename, application_name, state
            """;

    /** 쉬고 있지 않은 연결(도는 중 · 트랜잭션 연 채 멈춤 · 잠금 대기)을 오래된 순으로. 이 조회 자신은 뺀다. */
    static final String ACTIVITY_SQL = """
            select pid, usename, application_name, state, wait_event_type, wait_event,
                   extract(epoch from now() - query_start) as running_sec,
                   extract(epoch from now() - xact_start) as xact_sec,
                   cardinality(pg_blocking_pids(pid)) as blocked_by,
                   left(regexp_replace(query, '\\s+', ' ', 'g'), ?) as query
              from pg_stat_activity
             where pid <> pg_backend_pid()
               and state is not null
               and state <> 'idle'
               and backend_type = 'client backend'
             order by coalesce(xact_start, query_start) nulls last
             limit ?
            """;
}
