package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AiIndexStatusServiceTest {

    @Test
    void eachTypeBecomesOneRow() {
        Map<String, Object> body = Map.of("types", List.of(
                Map.of("type", "apt", "label", "아파트", "ready", true, "building", false,
                        "complexes", 27827, "built_at", "2026-12-24 11:03:48", "build_seconds", 111.7),
                Map.of("type", "rh", "label", "연립 · 다세대", "ready", false, "building", true, "complexes", 0),
                Map.of("type", "offi", "label", "오피스텔", "ready", false, "building", false,
                        "reason", "NOT_CONFIGURED", "complexes", 0)));
        List<Map<String, Object>> rows = AiIndexStatusService.toRows(body);
        assertEquals(3, rows.size());
        assertEquals("AI 분석", rows.get(0).get("domain"));
        assertEquals("OK", rows.get(0).get("status"));
        assertEquals(27827L, rows.get(0).get("row_count"));
        assertEquals("2026-12-24 11:03:48", rows.get(0).get("last_updated_at"));
        assertEquals("EMPTY", rows.get(1).get("status"));
        assertEquals("ERROR", rows.get(2).get("status"));
        assertTrue(String.valueOf(rows.get(2).get("note")).contains("NOT_CONFIGURED"));
        // 줄 키가 겹치면 화면 목록이 한 줄로 합쳐진다
        assertTrue(!rows.get(0).get("table_name").equals(rows.get(1).get("table_name")));
    }

    @Test
    void oldSingleTypeResponseStillWorks() {
        List<Map<String, Object>> rows = AiIndexStatusService.toRows(
                Map.of("ready", true, "complexes", 100, "label", "아파트"));
        assertEquals(1, rows.size());
        assertEquals("OK", rows.get(0).get("status"));
    }
}
