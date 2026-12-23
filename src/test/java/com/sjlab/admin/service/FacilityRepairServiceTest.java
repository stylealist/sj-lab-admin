package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FacilityRepairServiceTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 23);

    private static Map<String, Object> row(String id, String status, String inspected, String plan, String complete, Object cost) {
        Map<String, Object> m = new HashMap<>();
        m.put("total_id", id);
        m.put("fclt_nm", "시설 " + id);
        m.put("facility_condition", "BROKEN");
        m.put("inspected_date", inspected);
        m.put("work_status", status);
        m.put("plan_date", plan);
        m.put("complete_date", complete);
        m.put("cost", cost);
        m.put("sido_nm", "서울특별시");
        m.put("sgg_nm", "강남구");
        m.put("emd_nm", "역삼동");
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> summary(Map<String, Object> r) {
        return (Map<String, Object>) r.get("summary");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> r, String key) {
        return (List<Map<String, Object>>) r.get(key);
    }

    @Test
    void countsStatusesDoneRateAndDays() {
        List<Map<String, Object>> rows = List.of(
                row("A", "PENDING", "2026-11-20", null, null, null),
                row("B", "IN_PROGRESS", "2026-12-01", "2026-12-10", null, null),
                row("C", "DONE", "2026-09-01", "2026-09-10", "2026-09-11", new BigDecimal("1500000")),
                row("D", "DONE", "2026-12-01", null, "2026-12-05", null));
        Map<String, Object> r = FacilityRepairService.summarize(rows, Map.of("total", 2478L, "repair", 4L), true, TODAY);
        Map<String, Object> s = summary(r);
        assertEquals(2478L, s.get("total_facilities"));
        assertEquals(2, s.get("open"));
        assertEquals(2, s.get("done"));
        assertEquals(50.0, s.get("done_pct"));
        assertEquals(1, s.get("overdue")); // B: 계획일 12-10 이 지났고 아직 처리중
        assertEquals(1, s.get("stale_pending")); // A: 33일째 미접수
        assertEquals(33, s.get("oldest_pending_days"));
        assertEquals(7.0, s.get("avg_days_to_done")); // (10 + 4) / 2
        assertEquals(1500000L, s.get("done_cost_total"));
        assertEquals(false, s.get("truncated"));
    }

    @Test
    void sortsOverdueFirstAndDoneLast() {
        List<Map<String, Object>> rows = List.of(
                row("DONE1", "DONE", "2026-12-01", null, "2026-12-05", null),
                row("NEW", "PENDING", "2026-12-20", null, null, null),
                row("LATE", "RECEIVED", "2026-12-15", "2026-12-18", null, null),
                row("OLD", "PENDING", "2026-11-01", null, null, null));
        List<Map<String, Object>> items = list(
                FacilityRepairService.summarize(rows, Map.of("total", 10L, "repair", 4L), true, TODAY), "items");
        assertEquals(List.of("LATE", "OLD", "NEW", "DONE1"), items.stream().map(m -> m.get("total_id")).toList());
        assertEquals(5L, items.get(0).get("overdue_days"));
        assertEquals("서울특별시 강남구 역삼동", items.get(0).get("region"));
    }

    @Test
    void groupsRegionAndMonthsAndUnknownRegion() {
        Map<String, Object> noRegion = row("X", "PENDING", "2026-12-20", null, null, null);
        noRegion.remove("sgg_nm");
        noRegion.remove("sido_nm");
        noRegion.remove("emd_nm");
        List<Map<String, Object>> rows = List.of(
                row("A", "DONE", "2026-11-03", null, "2026-12-02", null),
                row("B", "PENDING", "2026-12-01", null, null, null),
                noRegion);
        Map<String, Object> r = FacilityRepairService.summarize(rows, Map.of("total", 3L, "repair", 3L), true, TODAY);
        List<Map<String, Object>> regions = list(r, "by_region");
        assertEquals("서울특별시 강남구", regions.get(0).get("region"));
        assertEquals(2, regions.get(0).get("count"));
        assertEquals(1, regions.get(0).get("done"));
        assertEquals("지역 확인 불가", regions.get(1).get("region"));
        List<Map<String, Object>> months = list(r, "monthly");
        assertEquals(12, months.size());
        Map<String, Object> dec = months.get(11);
        assertEquals("2026-12", dec.get("month"));
        assertEquals(2, dec.get("requested"));
        assertEquals(1, dec.get("done"));
        assertNull(list(r, "items").stream().filter(m -> "X".equals(m.get("total_id"))).findFirst().orElseThrow().get("region"));
    }

    @Test
    void alertsWhenWorkTableUnreadableOrTruncated() {
        List<Map<String, Object>> rows = List.of(row("A", "PENDING", "2026-12-20", null, null, null));
        Map<String, Object> r = FacilityRepairService.summarize(rows, Map.of("total", 5000L, "repair", 2500L), false, TODAY);
        assertEquals(false, r.get("work_ready"));
        assertEquals(true, summary(r).get("truncated"));
        List<Map<String, Object>> alerts = list(r, "alerts");
        assertTrue(alerts.stream().anyMatch(a -> String.valueOf(a.get("message")).contains("내업 기록 표")));
        assertTrue(alerts.stream().anyMatch(a -> String.valueOf(a.get("message")).contains("2000건")));
    }

    @Test
    void sameSidoAndSggNameIsWrittenOnce() {
        Map<String, Object> sejong = row("S", "PENDING", "2026-12-20", null, null, null);
        sejong.put("sido_nm", "세종특별자치시");
        sejong.put("sgg_nm", "세종특별자치시");
        sejong.put("emd_nm", "반곡동");
        Map<String, Object> r = FacilityRepairService.summarize(List.of(sejong), Map.of("total", 1L, "repair", 1L), true, TODAY);
        assertEquals("세종특별자치시 반곡동", list(r, "items").get(0).get("region"));
        assertEquals("세종특별자치시", list(r, "by_region").get(0).get("region"));
    }

    @Test
    void failedReloadKeepsLastGoodValueWithWarningFirst() {
        Map<String, Object> good = FacilityRepairService.summarize(
                List.of(row("A", "PENDING", "2026-11-01", null, null, null)), Map.of("total", 1L, "repair", 1L), true, TODAY);
        good.put("checked_at", "2026-12-23 10:00:00");
        Map<String, Object> r = FacilityRepairService.keepLastGood(good, "2026-12-23 10:10:00");
        assertEquals(true, r.get("ready"));
        assertEquals(true, r.get("stale"));
        assertEquals("2026-12-23 10:00:00", r.get("checked_at"));
        assertEquals(1, list(r, "items").size());
        List<Map<String, Object>> alerts = list(r, "alerts");
        assertEquals(list(good, "alerts").size() + 1, alerts.size());
        assertTrue(String.valueOf(alerts.get(0).get("message")).contains("2026-12-23 10:10:00"));
        assertNull(good.get("stale"));
    }

    @Test
    void emptyListHasNoRateAndNoAlerts() {
        Map<String, Object> r = FacilityRepairService.summarize(List.of(), Map.of("total", 2478L, "repair", 0L), true, TODAY);
        assertNull(summary(r).get("done_pct"));
        assertTrue(list(r, "alerts").isEmpty());
        assertEquals(5, list(r, "by_status").size());
    }
}
