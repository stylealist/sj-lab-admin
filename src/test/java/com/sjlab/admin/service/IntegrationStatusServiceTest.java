package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IntegrationStatusServiceTest {

    private static final long NOW = 1_800_000_000_000L;

    private static Map<String, Object> provider(String id, boolean configured, int calls, int ok, int fail,
            Long lastOk, Long lastError, String code, Integer cap) {
        Map<String, Object> p = new HashMap<>();
        p.put("id", id);
        p.put("label", id.toUpperCase());
        p.put("vendor", "v");
        p.put("purpose", "p");
        p.put("configured", configured);
        p.put("daily_cap", cap);
        p.put("calls_today", calls);
        p.put("ok_today", ok);
        p.put("fail_today", fail);
        p.put("sum_ms_today", calls * 100L);
        p.put("errors_today", code == null ? Map.of() : Map.of(code, fail));
        p.put("calls_total", calls);
        p.put("fail_total", fail);
        p.put("last_call_ms", lastOk);
        p.put("last_ok_ms", lastOk);
        p.put("last_error_ms", lastError);
        p.put("last_error_code", code);
        p.put("last_http_status", "KEY_REJECTED".equals(code) ? 401 : null);
        p.put("blocked_until_ms", null);
        p.put("blocked_code", null);
        return p;
    }

    private static IntegrationStatusService.InstanceRead body(Map<String, Object>... providers) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("format", 1);
        b.put("service", "svc");
        b.put("started_ms", NOW - 3_600_000L);
        b.put("providers", List.of(providers));
        return new IntegrationStatusService.InstanceRead(b, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> item(Map<String, Object> out, String id) {
        for (Map<String, Object> m : (List<Map<String, Object>>) out.get("items")) {
            if (id.equals(m.get("id"))) return m;
        }
        throw new AssertionError("없음: " + id);
    }

    @Test
    @SuppressWarnings("unchecked")
    void mergesInstancesAndDecidesStates() {
        Map<String, List<IntegrationStatusService.InstanceRead>> reads = new HashMap<>();
        reads.put("SJ-LAB-ESTATE", List.of(
                body(provider("tmap", true, 10, 10, 0, NOW - 1000, null, null, null),
                        provider("kakao-transit", true, 5, 4, 1, NOW - 9000, NOW - 1000, "KEY_REJECTED", 900),
                        provider("tago", false, 0, 0, 0, null, null, null, 3000)),
                body(provider("tmap", true, 4, 3, 1, NOW - 500, NOW - 2000, "TIMEOUT", null),
                        provider("kakao-transit", true, 0, 0, 0, null, null, null, 900),
                        provider("tago", false, 0, 0, 0, null, null, null, 3000))));
        reads.put("SJ-LAB-AUTHSERVER", List.of(new IntegrationStatusService.InstanceRead(null, "OLD_VERSION")));
        Map<String, Integer> registered = Map.of("SJ-LAB-ESTATE", 2, "SJ-LAB-AUTHSERVER", 1, "MAPSERVICE-REST", 0);

        Map<String, Object> out = IntegrationStatusService.summarize(reads, registered, true, NOW);

        Map<String, Object> tmap = item(out, "tmap");
        assertEquals(14L, tmap.get("calls_today"));
        assertEquals(1L, tmap.get("fail_today"));
        assertEquals("OK", tmap.get("state")); // 마지막 성공이 마지막 실패보다 늦다
        assertEquals(10L, tmap.get("cap_peak"));

        Map<String, Object> kakao = item(out, "kakao-transit");
        assertEquals("KEY_ERROR", kakao.get("state"));
        assertEquals("danger", kakao.get("tone"));
        assertEquals(401, kakao.get("last_http_status"));

        assertEquals("OFF", item(out, "tago").get("state"));

        List<Map<String, Object>> services = (List<Map<String, Object>>) out.get("services");
        assertEquals("OK", services.get(0).get("status"));
        assertEquals("OLD_VERSION", services.get(1).get("status"));
        assertEquals("NOT_REGISTERED", services.get(2).get("status"));

        Map<String, Object> summary = (Map<String, Object>) out.get("summary");
        assertEquals(1, summary.get("danger"));
        assertEquals(1, summary.get("ok"));
        assertEquals(1, summary.get("off"));
        List<Map<String, Object>> alerts = (List<Map<String, Object>>) out.get("alerts");
        assertEquals("danger", alerts.get(0).get("level"));
    }

    @Test
    void capAndIdleAndPartial() {
        IntegrationStatusService.Source src = IntegrationStatusService.SOURCES.get(0);
        // 하루 한도를 다 쓴 서버가 하나라도 있으면 그날은 더 부르지 않는다
        Map<String, Object> capped = IntegrationStatusService.merge(List.of(
                provider("osm-bike", true, 2000, 2000, 0, NOW - 10, null, null, 2000)), src, 1, NOW);
        assertEquals("CAP_REACHED", capped.get("state"));
        Map<String, Object> near = IntegrationStatusService.merge(List.of(
                provider("osm-bike", true, 1700, 1700, 0, NOW - 10, null, null, 2000)), src, 1, NOW);
        assertEquals("CAP_NEAR", near.get("state"));
        Map<String, Object> idle = IntegrationStatusService.merge(List.of(
                provider("tmap", true, 0, 0, 0, null, null, null, null)), src, 1, NOW);
        assertEquals("IDLE", idle.get("state"));
        assertEquals("neutral", idle.get("tone"));
        Map<String, Object> partial = IntegrationStatusService.merge(List.of(
                provider("tmap", true, 1, 1, 0, NOW, null, null, null),
                provider("tmap", false, 0, 0, 0, null, null, null, null)), src, 2, NOW);
        assertEquals("PARTIAL", partial.get("state"));
    }

    @Test
    void blockedAndManyFailures() {
        IntegrationStatusService.Source src = IntegrationStatusService.SOURCES.get(0);
        Map<String, Object> p = provider("kakao-transit", true, 3, 3, 0, NOW - 100, null, null, 900);
        p.put("blocked_until_ms", NOW + 600_000);
        p.put("blocked_code", "QUOTA_EXCEEDED");
        Map<String, Object> blocked = IntegrationStatusService.merge(List.of(p), src, 1, NOW);
        assertEquals("BLOCKED", blocked.get("state"));
        assertEquals("warn", blocked.get("tone"));
        assertTrue(String.valueOf(blocked.get("note")).contains("한도"));

        Map<String, Object> failing = IntegrationStatusService.merge(List.of(
                provider("seoul-transit", true, 10, 7, 3, NOW - 10, NOW - 500, "UPSTREAM_ERROR", 900)), src, 1, NOW);
        assertEquals("DEGRADED", failing.get("state"));
        assertFalse(String.valueOf(failing.get("note")).isEmpty());
    }

    @Test
    void notCoveredListsScheduler() {
        Map<String, Object> out = IntegrationStatusService.summarize(Map.of(), Map.of(), false, NOW);
        assertTrue(String.valueOf(out.get("not_covered")).contains("수집"));
    }
}
