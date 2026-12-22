package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sjlab.admin.controller.AdminController.BadRequestException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 공지 · OpenAPI 계정 정책 입력 검사(2026-12-22). DB 없이 돈다. */
class ManageInputTest {

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void noticeDefaultsAndLineBreaks() {
        NoticeService.Input in = NoticeService.Input.parse(body("message", "  오늘 밤\n점검합니다  "), null);
        assertEquals("오늘 밤 점검합니다", in.message);
        assertEquals("INFO", in.level);
        assertNull(in.sites, "사이트를 안 고르면 전체(null)");
        assertNull(in.startsAt);
    }

    @Test
    void noticeAllSitesMeansEveryone() {
        NoticeService.Input in = NoticeService.Input.parse(
                body("message", "a", "sites", List.of("hub", "map", "estate", "openapi", "admin")), null);
        assertNull(in.sites);
        NoticeService.Input some = NoticeService.Input.parse(body("message", "a", "sites", List.of("MAP", "estate")), null);
        assertEquals("map,estate", some.sites);
    }

    @Test
    void noticeRejectsBadValues() {
        assertThrows(BadRequestException.class, () -> NoticeService.Input.parse(body("message", "  "), null));
        assertThrows(BadRequestException.class, () -> NoticeService.Input.parse(body("message", "x".repeat(301)), null));
        assertThrows(BadRequestException.class, () -> NoticeService.Input.parse(body("message", "a", "level", "LOUD"), null));
        assertThrows(BadRequestException.class, () -> NoticeService.Input.parse(body("message", "a", "sites", List.of("nope")), null));
        assertThrows(BadRequestException.class,
                () -> NoticeService.Input.parse(body("message", "a", "link_url", "javascript:alert(1)"), null));
        assertThrows(BadRequestException.class,
                () -> NoticeService.Input.parse(body("message", "a", "starts_at", "내일"), null));
    }

    @Test
    void noticeTimesAreKoreanWhenNoZone() {
        NoticeService.Input in = NoticeService.Input.parse(
                body("message", "a", "starts_at", "2026-12-22T15:00", "ends_at", "2026-12-22 18:30"), null);
        assertEquals(Instant.parse("2026-12-22T06:00:00Z"), in.startsAt.toInstant());
        assertEquals(Instant.parse("2026-12-22T09:30:00Z"), in.endsAt.toInstant());
        assertThrows(BadRequestException.class, () -> NoticeService.Input.parse(
                body("message", "a", "starts_at", "2026-12-22T15:00", "ends_at", "2026-12-22T15:00"), null));
        // 시작을 비우면 "지금" 과 견준다
        assertThrows(BadRequestException.class, () -> NoticeService.Input.parse(
                body("message", "a", "ends_at", "2026-12-22T15:00"), Instant.parse("2026-12-22T07:00:00Z")));
    }

    @Test
    void policyInput() {
        KeyPolicyService.Input in = KeyPolicyService.Input.parse(
                body("owner_username", " demo ", "daily_quota", "5000", "suspended", true, "reason", " 과다 \n호출 "));
        assertEquals("demo", in.owner);
        assertEquals(5000, in.quota);
        assertTrue(in.suspended);
        assertEquals("과다 호출", in.reason);

        KeyPolicyService.Input reset = KeyPolicyService.Input.parse(body("owner_username", "demo", "daily_quota", ""));
        assertNull(reset.quota);
        assertFalse(reset.suspended);

        assertThrows(BadRequestException.class, () -> KeyPolicyService.Input.parse(body("daily_quota", 1)));
        assertThrows(BadRequestException.class,
                () -> KeyPolicyService.Input.parse(body("owner_username", "a", "daily_quota", -1)));
        assertThrows(BadRequestException.class,
                () -> KeyPolicyService.Input.parse(body("owner_username", "a", "daily_quota", "많이")));
    }

    @Test
    void mergeUsesPolicyQuotaFirst() {
        List<Map<String, Object>> keys = new ArrayList<>();
        keys.add(new LinkedHashMap<>(Map.of("owner_username", "demo", "daily_quota", 1000)));
        keys.add(new LinkedHashMap<>(Map.of("owner_username", "other", "daily_quota", 1000)));
        Map<String, Object> policy = new HashMap<>();
        policy.put("policy_quota", 50);
        policy.put("suspended", true);
        policy.put("suspend_reason", "과다 호출");
        KeyPolicyService.merge(keys, Map.of("demo", policy));
        assertEquals(50, keys.get(0).get("effective_quota"));
        assertEquals(true, keys.get(0).get("suspended"));
        assertEquals(1000, keys.get(1).get("effective_quota"));
        assertEquals(false, keys.get(1).get("suspended"));
    }

    @Test
    void tourHidesNoticeAuthorAndSuspendReason() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("message", "점검");
        row.put("created_by", "admin01");
        row.put("updated_by", null);
        Map<String, Object> masked = TourMasker.notices(Map.of("items", List.of(row)));
        @SuppressWarnings("unchecked")
        Map<String, Object> first = ((List<Map<String, Object>>) masked.get("items")).get(0);
        assertEquals("관리자", first.get("created_by"));
        assertNull(first.get("updated_by"));
        assertEquals("admin01", row.get("created_by"), "원본은 그대로");

        Map<String, Object> key = new LinkedHashMap<>();
        key.put("owner_username", "demo");
        key.put("key_prefix", "sjlab_ab");
        key.put("label", "내 키");
        key.put("suspend_reason", "과다 호출");
        key.put("suspended", true);
        Map<String, Object> maskedKeys = TourMasker.openApi(Map.of("keys", List.of(key)));
        @SuppressWarnings("unchecked")
        Map<String, Object> k = ((List<Map<String, Object>>) maskedKeys.get("keys")).get(0);
        assertEquals(TourMasker.HIDDEN, k.get("suspend_reason"));
        assertEquals(true, k.get("suspended"));
    }
}
