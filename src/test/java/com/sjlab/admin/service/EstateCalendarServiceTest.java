package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class EstateCalendarServiceTest {

    private static final YearMonth NOW = YearMonth.of(2026, 12);

    /** 2025-01 부터 이번 달까지 매달 n 건, 단 빠뜨릴 달 · 바꿀 달을 받는다. */
    private static EstateCalendarService.Counted counted(long n, Map<String, Long> overrides, YearMonth until) {
        Map<YearMonth, Long> m = new TreeMap<>();
        for (YearMonth ym = YearMonth.of(2025, 1); !ym.isAfter(until); ym = ym.plusMonths(1)) {
            m.put(ym, n);
        }
        overrides.forEach((k, v) -> {
            if (v == null) {
                m.remove(YearMonth.parse(k));
            } else {
                m.put(YearMonth.parse(k), v);
            }
        });
        return new EstateCalendarService.Counted(m, "2026-12-23 01:00:00", "2026-12-23 01:00:00", 1000, null, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> table(Map<String, Object> r, String key) {
        return ((List<Map<String, Object>>) r.get("tables")).stream()
                .filter(t -> key.equals(t.get("key"))).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> alerts(Map<String, Object> r) {
        return (List<Map<String, Object>>) r.get("alerts");
    }

    @Test
    void healthyTableHasNoFlagsAndOpenMonthsAreNotJudged() {
        Map<String, Long> o = new HashMap<>();
        o.put("2026-11", 300L); // 열린 달: 적어도 판단하지 않는다
        o.put("2026-12", 10L);
        Map<String, Object> r = EstateCalendarService.summarize(Map.of("apt_trade", counted(1000, o, NOW)), NOW);
        Map<String, Object> t = table(r, "apt_trade");
        assertEquals("OK", t.get("status"));
        assertEquals(List.of(), t.get("missing_months"));
        assertEquals(List.of(), t.get("low_months"));
        assertEquals(false, t.get("stale"));
        assertEquals("2025-01", t.get("first_month"));
        assertEquals("2026-12", t.get("last_month"));
        assertEquals(22 * 1000L + 300 + 10, t.get("total"));
        List<Map<String, Object>> months = (List<Map<String, Object>>) t.get("months");
        assertEquals(24, months.size());
        assertEquals("OPEN", months.get(23).get("flag"));
        assertEquals("OPEN", months.get(22).get("flag"));
        assertEquals("OK", months.get(21).get("flag"));
    }

    @Test
    void missingAndLowMonthsAreFound() {
        Map<String, Long> o = new HashMap<>();
        o.put("2025-06", null); // 0건
        o.put("2025-09", 100L); // 이웃 가운데값 1000 의 10%
        o.put("2025-10", 400L); // 40% 는 적음이 아니다
        Map<String, Object> r = EstateCalendarService.summarize(Map.of("apt_rent", counted(1000, o, NOW)), NOW);
        Map<String, Object> t = table(r, "apt_rent");
        assertEquals(List.of("2025-06"), t.get("missing_months"));
        assertEquals(List.of("2025-09"), t.get("low_months"));
        assertTrue(alerts(r).stream().anyMatch(a -> "danger".equals(a.get("level")) && String.valueOf(a.get("message")).contains("2025-06")));
        assertTrue(alerts(r).stream().anyMatch(a -> "warn".equals(a.get("level")) && String.valueOf(a.get("message")).contains("2025-09")));
        Map<String, Object> s = (Map<String, Object>) r.get("summary");
        assertEquals(1, s.get("missing_months"));
        assertEquals(1, s.get("low_months"));
    }

    @Test
    void slowMarketDeclineIsNotLow() {
        // 2022년처럼 달마다 조금씩 줄어드는 것은 이웃도 함께 낮아 적음으로 보지 않는다.
        Map<String, Long> o = new HashMap<>();
        long v = 4000;
        for (YearMonth ym = YearMonth.of(2025, 1); ym.isBefore(YearMonth.of(2026, 1)); ym = ym.plusMonths(1)) {
            o.put(ym.toString(), v);
            v = Math.round(v * 0.82);
        }
        Map<String, Object> r = EstateCalendarService.summarize(Map.of("apt_trade", counted(800, o, NOW)), NOW);
        assertEquals(List.of(), table(r, "apt_trade").get("low_months"));
    }

    @Test
    void stoppedCollectionIsStale() {
        // 2026-09 에서 멈췄다. 열린 달(11 · 12) 바로 앞 10월까지는 있어야 한다.
        Map<String, Object> r = EstateCalendarService.summarize(
                Map.of("offi_trade", counted(500, Map.of(), YearMonth.of(2026, 9))), NOW);
        Map<String, Object> t = table(r, "offi_trade");
        assertEquals(true, t.get("stale"));
        assertEquals("2026-09", t.get("last_month"));
        // 멈춘 뒤 10월은 0건이라 빠진 달로도 잡힌다.
        assertEquals(List.of("2026-10"), t.get("missing_months"));
        assertTrue(alerts(r).stream().anyMatch(a -> String.valueOf(a.get("message")).contains("scheduler")));
    }

    @Test
    void countOrderCoversEveryTableOnce() {
        assertEquals(EstateCalendarService.SPECS.size(), EstateCalendarService.COUNT_ORDER.size());
        assertEquals(
                EstateCalendarService.SPECS.stream().map(EstateCalendarService.Spec::key).sorted().toList(),
                EstateCalendarService.COUNT_ORDER.stream().sorted().toList());
    }

    @Test
    void uncountedAndFailedTablesAreReportedSeparately() {
        Map<String, EstateCalendarService.Counted> state = new HashMap<>();
        state.put("apt_trade", counted(1000, Map.of(), NOW));
        state.put("rh_rent", new EstateCalendarService.Counted(Map.of(), null, null, 0, "세지 못했습니다(X).", "FAILED"));
        EstateCalendarService.Counted good = counted(700, Map.of(), NOW);
        state.put("sh_trade", new EstateCalendarService.Counted(good.counts(), good.fullAt(), good.recentAt(), 1, "세지 못했습니다(X).", "STALE"));
        Map<String, Object> r = EstateCalendarService.summarize(state, NOW);
        assertEquals("COUNTING", table(r, "apt_rent").get("status"));
        assertEquals("FAILED", table(r, "rh_rent").get("status"));
        assertEquals("OK", table(r, "sh_trade").get("status"));
        Map<String, Object> s = (Map<String, Object>) r.get("summary");
        assertEquals(2, s.get("ok_tables"));
        assertEquals(8, s.get("tables"));
        assertTrue(alerts(r).stream().anyMatch(a -> String.valueOf(a.get("message")).startsWith("단독다가구 매매: 방금 다시 세기가 실패")));
        assertFalse(alerts(r).stream().anyMatch(a -> String.valueOf(a.get("message")).contains("아파트 전월세")));
    }
}
