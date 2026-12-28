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

    @Test
    void compareRowShowsModelState() {
        Map<String, Object> ready = AiIndexStatusService.compareRow(Map.of(
                "ready", true, "summaries_today", 12, "last_summary_at", "2026-12-28 09:58:25",
                "llm", Map.of("ready", true, "reason", "READY", "calls_today", 10, "used_today", 7,
                        "failed_today", 3, "skipped_today", 0, "avg_ms_today", 14508)));
        assertEquals("OK", ready.get("status"));
        assertEquals(12L, ready.get("row_count"));
        assertEquals("비교 요약 · 언어 모델", ready.get("label"));
        String note = String.valueOf(ready.get("note"));
        assertTrue(note.contains("10번 물어 7번 씀"), note);
        assertTrue(note.contains("검사에 걸려 버림 3"), note);
        assertTrue(note.contains("14.5초"), note);

        // 모델이 뜨는 중이어도 표 문장은 나가므로 OK
        Map<String, Object> warming = AiIndexStatusService.compareRow(Map.of(
                "ready", true, "llm", Map.of("ready", false, "reason", "WARMING_UP")));
        assertEquals("OK", warming.get("status"));
        assertTrue(String.valueOf(warming.get("note")).contains("뜨는 중"));

        // 모델이 멈추면 ERROR 로 눈에 띄게
        Map<String, Object> broken = AiIndexStatusService.compareRow(Map.of(
                "ready", true, "llm", Map.of("ready", false, "reason", "START_FAILED")));
        assertEquals("ERROR", broken.get("status"));
        assertTrue(String.valueOf(broken.get("note")).contains("표 문장만"));

        // 줄 키가 비슷한 단지 줄과 겹치지 않는다
        assertTrue(!AiIndexStatusService.STATUS_PATH.equals(broken.get("table_name")));
    }
}
