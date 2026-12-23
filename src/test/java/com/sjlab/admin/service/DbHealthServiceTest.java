package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** DB 상태판: 쿼리 결과를 응답으로 옮기는 계산 · 경고 · 둘러보기 가리기를 DB 없이 확인한다. */
class DbHealthServiceTest {

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> server(boolean canReadAll) {
        return row(
                "version", "17.0", "database", "sjlab", "uptime_sec", 7200.0,
                "max_connections", 100, "reserved_connections", 3, "est_db_bytes", 18_000_000_000L,
                "xact_commit", 990L, "xact_rollback", 10L, "blks_hit", 9_000L, "blks_read", 1_000L,
                "deadlocks", 0L, "temp_files", 5L, "temp_bytes", 100L, "can_read_all", canReadAll);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sample(boolean canReadAll, int jdbcConnections) {
        Map<String, Object> result = new LinkedHashMap<>();
        DbHealthService.fill(result,
                server(canReadAll),
                List.of(
                        row("schema_name", "estate", "table_name", "apt_rent", "est_rows", 11_000_000L,
                                "total_bytes", 7_000L, "table_bytes", 5_000L, "index_bytes", 2_000L, "toast_bytes", 0L,
                                "live_rows", 70_000L, "dead_rows", 30_000L),
                        row("schema_name", "estate", "table_name", "apt_trade", "est_rows", -1L,
                                "total_bytes", 4_000L, "live_rows", 10L, "dead_rows", 0L),
                        row("schema_name", "map", "table_name", "school", "est_rows", 12_000L, "total_bytes", 300L)),
                List.of(
                        row("usename", "openapi_svc", "application_name", "PostgreSQL JDBC Driver", "state", "idle",
                                "is_self", true, "cnt", (long) jdbcConnections),
                        row("usename", "someone", "application_name", "DBeaver 23 - SQLEditor <a.sql>", "state", null, "cnt", 2L),
                        row("usename", null, "application_name", "", "state", null, "cnt", 4L)),
                List.of(row("pid", 11, "usename", "openapi_svc", "application_name", "PostgreSQL JDBC Driver",
                        "state", "active", "wait_event_type", "Lock", "running_sec", 75.0, "xact_sec", 75.0,
                        "blocked_by", 1, "query", "select 1")),
                List.of("pg_trgm", "postgis"));
        return result;
    }

    @Test
    @SuppressWarnings("unchecked")
    void groupsSizesBySchemaAndCountsConnections() {
        Map<String, Object> out = sample(false, 40);

        Map<String, Object> size = (Map<String, Object>) out.get("size");
        List<Map<String, Object>> schemas = (List<Map<String, Object>>) size.get("schemas");
        assertEquals("estate", schemas.get(0).get("schema_name"));
        assertEquals(11_000L, schemas.get(0).get("total_bytes"));
        assertEquals(2, schemas.get(0).get("table_count"));
        // 분석 전 표(reltuples = -1)는 건수를 비우고 합계에 넣지 않는다.
        assertEquals(11_000_000L, schemas.get(0).get("est_rows"));
        List<Map<String, Object>> tables = (List<Map<String, Object>>) out.get("tables");
        assertEquals(null, tables.get(1).get("est_rows"));
        assertEquals(30.0, tables.get(0).get("dead_pct"));
        assertEquals(true, tables.get(0).get("needs_vacuum"));

        Map<String, Object> conn = (Map<String, Object>) out.get("connections");
        assertEquals(42, conn.get("used"));          // 시스템 프로세스(계정 없음) 4개는 빼고 센다
        assertEquals(4, conn.get("system_processes"));
        assertEquals(97, conn.get("usable_connections"));
        assertEquals("DB 도구", ((List<Map<String, Object>>) conn.get("by_account")).get(1).get("app_kind"));

        Map<String, Object> act = (Map<String, Object>) out.get("activity");
        assertEquals("own", act.get("scope"));
        assertEquals(1, act.get("lock_waits"));
        assertEquals(1, act.get("long_running"));

        Map<String, Object> stats = (Map<String, Object>) out.get("stats");
        assertEquals(90.0, stats.get("cache_hit_pct"));
        assertEquals(1.0, stats.get("rollback_pct"));
        assertFalse((Boolean) out.get("slow_query_ready"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void raisesConnectionAlertsByUsage() {
        List<Map<String, Object>> calm = (List<Map<String, Object>>) sample(true, 40).get("alerts");
        assertFalse(calm.stream().anyMatch(a -> String.valueOf(a.get("message")).startsWith("연결")));

        List<Map<String, Object>> busy = (List<Map<String, Object>>) sample(true, 78).get("alerts");
        assertTrue(busy.stream().anyMatch(a -> "warn".equals(a.get("level")) && String.valueOf(a.get("message")).startsWith("연결이 많")));

        List<Map<String, Object>> full = (List<Map<String, Object>>) sample(true, 88).get("alerts");
        assertTrue(full.stream().anyMatch(a -> "danger".equals(a.get("level"))));
        assertEquals("all", ((Map<String, Object>) sample(true, 1).get("activity")).get("scope"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void tourHidesAccountsAppNamesAndQueriesWithoutTouchingSource() {
        Map<String, Object> src = sample(false, 40);
        Map<String, Object> out = TourMasker.db(src);

        List<Map<String, Object>> accounts =
                (List<Map<String, Object>>) ((Map<String, Object>) out.get("connections")).get("by_account");
        assertEquals("계정 01", accounts.get(0).get("usename"));
        assertEquals("계정 02", accounts.get(1).get("usename"));
        assertEquals("DB 도구", accounts.get(1).get("application_name"));
        assertEquals(2, accounts.get(1).get("count"));

        List<Map<String, Object>> items =
                (List<Map<String, Object>>) ((Map<String, Object>) out.get("activity")).get("items");
        assertEquals("계정 01", items.get(0).get("usename"));   // 연결 목록과 같은 가명
        assertEquals(TourMasker.HIDDEN, items.get(0).get("query"));
        assertEquals(true, out.get("masked"));

        // 원본(캐시)은 그대로다.
        List<Map<String, Object>> srcAccounts =
                (List<Map<String, Object>>) ((Map<String, Object>) src.get("connections")).get("by_account");
        assertEquals("openapi_svc", srcAccounts.get(0).get("usename"));
        assertEquals("select 1",
                ((List<Map<String, Object>>) ((Map<String, Object>) src.get("activity")).get("items")).get(0).get("query"));
        assertFalse(src.containsKey("masked"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void stillCountsConnectionsWhenServerInfoIsMissing() {
        // 서버 정보 조각만 시간을 넘긴 경우: 최대 연결 수를 모르니 비율 · 경고는 내지 않고 연결은 센다.
        Map<String, Object> result = new LinkedHashMap<>();
        DbHealthService.fill(result, Map.of(), List.of(),
                List.of(row("usename", "openapi_svc", "application_name", "PostgreSQL JDBC Driver", "state", "idle", "cnt", 95L)),
                List.of(), List.of());
        Map<String, Object> conn = (Map<String, Object>) result.get("connections");
        assertEquals(95, conn.get("used"));
        assertEquals(null, conn.get("used_pct"));
        assertEquals(null, conn.get("max_connections"));
        assertEquals(null, ((Map<String, Object>) result.get("size")).get("total_bytes"));
        assertTrue(((List<Map<String, Object>>) result.get("alerts")).isEmpty());
    }

    @Test
    void classifiesProgramNames() {
        assertEquals("서버(JDBC)", DbHealthService.appKind("PostgreSQL JDBC Driver"));
        assertEquals("DB 도구", DbHealthService.appKind("DBeaver 23.0.2 - Main <sjlab>"));
        assertEquals("이름 없음", DbHealthService.appKind(""));
        assertEquals("기타", DbHealthService.appKind("something"));
    }
}
