package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 둘러보기 모드에서 사람·내부 주소를 가리고, 원본(캐시)은 건드리지 않는지 확인한다. */
class TourMaskerTest {

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void membersGetSamePseudonymAcrossListsAndHideTargets() {
        Map<String, Object> src = row(
                "summary", row("active_users", 2),
                "users", new ArrayList<>(List.of(row("username", "alice", "favorite_count", 3), row("username", "bob"))),
                "recent_activities", new ArrayList<>(List.of(
                        row("activity_type", "FAVORITE", "username", "bob", "target_name", "은마", "sub_info", "대치동"),
                        row("activity_type", "PLAN", "username", "alice", "target_name", "11680-1", "sub_info", "2026-12-20 (PLANNED)"))));

        Map<String, Object> out = TourMasker.members(src);
        @SuppressWarnings("unchecked") List<Map<String, Object>> users = (List<Map<String, Object>>) out.get("users");
        @SuppressWarnings("unchecked") List<Map<String, Object>> acts = (List<Map<String, Object>>) out.get("recent_activities");

        assertEquals("회원 01", users.get(0).get("username"));
        assertEquals("회원 02", users.get(1).get("username"));
        assertEquals(3, users.get(0).get("favorite_count"));
        assertEquals("회원 02", acts.get(0).get("username"));
        assertEquals(TourMasker.HIDDEN, acts.get(0).get("target_name"));
        assertEquals("", acts.get(0).get("sub_info"));
        assertEquals("2026-12-20 (PLANNED)", acts.get(1).get("sub_info"));
        assertEquals(Boolean.TRUE, out.get("masked"));

        // 원본(캐시)은 그대로여야 한다 — 관리자에게 가린 값이 나가면 안 된다.
        @SuppressWarnings("unchecked") List<Map<String, Object>> srcUsers = (List<Map<String, Object>>) src.get("users");
        assertEquals("alice", srcUsers.get(0).get("username"));
        assertFalse(src.containsKey("masked"));
    }

    @Test
    void openApiHidesOwnerPrefixAndLabel() {
        Map<String, Object> src = row("keys", List.of(
                row("owner_username", "alice", "key_prefix", "sjk_ab12", "label", "내 서버", "today_calls", 5L),
                row("owner_username", "alice", "key_prefix", "sjk_cd34", "label", null)));
        @SuppressWarnings("unchecked") List<Map<String, Object>> keys =
                (List<Map<String, Object>>) TourMasker.openApi(src).get("keys");
        assertEquals("회원 01", keys.get(0).get("owner_username"));
        assertEquals("회원 01", keys.get(1).get("owner_username"));
        assertEquals("****", keys.get(0).get("key_prefix"));
        assertEquals(TourMasker.HIDDEN, keys.get(0).get("label"));
        assertNull(keys.get(1).get("label"));
        assertEquals(5L, keys.get(0).get("today_calls"));
    }

    @Test
    void servicesHideInternalAddresses() {
        Map<String, Object> src = row("items", List.of(row("service_id", "SJ-LAB-ESTATE", "status", "UP",
                "instances", List.of(row("instance_id", "pod-x:1", "host", "10.0.0.5", "port", 8080)))));
        @SuppressWarnings("unchecked") Map<String, Object> item =
                ((List<Map<String, Object>>) TourMasker.services(src).get("items")).get(0);
        @SuppressWarnings("unchecked") Map<String, Object> inst = ((List<Map<String, Object>>) item.get("instances")).get(0);
        assertEquals("UP", item.get("status"));
        assertFalse(String.valueOf(inst.get("host")).contains("10.0.0.5"));
        assertNull(inst.get("port"));
        assertEquals("instance-1", inst.get("instance_id"));
        assertTrue(TourMasker.markOnly(row("a", 1)).containsKey("masked"));
    }

    @Test
    void visitsHideUsernameAndIpTail() {
        Map<String, Object> src = row(
                "identity_ready", true,
                "viewer_ip", "211.36.10.20",
                "people", List.of(row("username", "alice", "client_ip", "211.36.10.20", "views", 3L)),
                "recent", List.of(row("username", "alice", "client_ip", "211.36.10.20"),
                        row("username", null, "client_ip", "2001:db8:aa::1")));
        Map<String, Object> out = TourMasker.visits(src);
        @SuppressWarnings("unchecked") List<Map<String, Object>> people = (List<Map<String, Object>>) out.get("people");
        @SuppressWarnings("unchecked") List<Map<String, Object>> recent = (List<Map<String, Object>>) out.get("recent");
        assertEquals("회원 01", people.get(0).get("username"));
        assertEquals("회원 01", recent.get(0).get("username"));
        assertEquals("211.36.*.*", people.get(0).get("client_ip"));
        assertNull(recent.get(1).get("username"));
        assertEquals("2001:db8:*", recent.get(1).get("client_ip"));
        assertEquals("211.36.*.*", out.get("viewer_ip"));
        assertEquals(3L, people.get(0).get("views"));
        assertEquals("alice", ((List<Map<String, Object>>) src.get("people")).get(0).get("username"));
        assertTrue(Boolean.TRUE.equals(out.get("masked")));
    }

    @Test
    void dataRowsHideNamesAddressesAndCoordinates() {
        Map<String, Object> src = row(
                "rows", List.of(row(
                        "apt_nm", "은마",
                        "bplc_nm", "현대백화점 판교점",
                        "jibun", "316",
                        "lon", 127.06,
                        "deal_amount", 150000,
                        "geocode_status", "OK")));
        Map<String, Object> out = TourMasker.dataRows(src);
        @SuppressWarnings("unchecked") List<Map<String, Object>> masked =
                (List<Map<String, Object>>) out.get("rows");
        assertEquals(TourMasker.HIDDEN, masked.get(0).get("apt_nm"));
        assertEquals(TourMasker.HIDDEN, masked.get(0).get("bplc_nm"));
        assertEquals(TourMasker.HIDDEN, masked.get(0).get("jibun"));
        assertEquals(TourMasker.HIDDEN, masked.get(0).get("lon"));
        assertEquals(150000, masked.get(0).get("deal_amount"));
        assertEquals("OK", masked.get(0).get("geocode_status"));
        assertEquals("은마", ((List<Map<String, Object>>) src.get("rows")).get(0).get("apt_nm"));
        assertTrue(Boolean.TRUE.equals(out.get("masked")));
    }
}
