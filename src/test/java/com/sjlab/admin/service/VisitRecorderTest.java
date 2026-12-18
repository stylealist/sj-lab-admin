package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sjlab.admin.config.AdminDataSourceConfig;
import org.junit.jupiter.api.Test;

/** 접속 기록: 경로 정리 · 익명 값 · 받지 않을 기록 · 횟수 제한. DB 없이 돈다. */
class VisitRecorderTest {

    private final VisitRecorder recorder = new VisitRecorder(new AdminDataSourceConfig());

    @Test
    void pathDropsQueryAndHashSoTokensNeverStored() {
        assertEquals("/estate/", VisitRecorder.cleanPath("/estate/?x=1#auth_token=abc"));
        assertEquals("/", VisitRecorder.cleanPath("#auth_token=abc"));
        assertEquals(200, VisitRecorder.cleanPath("/" + "a".repeat(400)).length());
    }

    @Test
    void visitorKeyIsStableWithinDayAndHidesIdentity() {
        String a1 = recorder.visitorKey("u:alice");
        String a2 = recorder.visitorKey("u:alice");
        String b = recorder.visitorKey("u:bob");
        assertEquals(a1, a2);
        assertNotEquals(a1, b);
        assertEquals(64, a1.length());
        assertFalse(a1.contains("alice"));
        // 다른 서버(다른 무작위 값)에서는 같은 사람도 다른 값 — 무작위 값 없이는 되짚을 수 없다
        assertNotEquals(a1, new VisitRecorder(new AdminDataSourceConfig()).visitorKey("u:alice"));
    }

    @Test
    void rejectsUnknownSiteAndAnonymousNonLoginAndNeverThrowsWithoutDb() {
        assertFalse(recorder.record("evil", "/", false, "alice", "1.2.3.4"));
        assertFalse(recorder.record("hub", "/", false, null, "1.2.3.4"));
        // DB 접속 정보가 없으면 조용히 false
        assertFalse(recorder.record("login", "/auth/login.html", true, null, "1.2.3.4"));
        assertFalse(recorder.record("hub", "/", false, "alice", "1.2.3.4"));
        assertFalse(recorder.isReady());
    }

    @Test
    void limitsBurstsPerVisitor() {
        int allowed = 0;
        for (int i = 0; i < 50; i++) {
            if (recorder.withinLimit("k")) {
                allowed++;
            }
        }
        assertEquals(30, allowed);
        assertTrue(recorder.withinLimit("other"));
    }

    @Test
    void cleansIpValues() {
        assertEquals("1.2.3.4", VisitRecorder.cleanIp(" 1.2.3.4 "));
        assertEquals("1.2.3.4", VisitRecorder.cleanIp("1.2.3.4:51234"));
        assertEquals("2001:db8::1", VisitRecorder.cleanIp("2001:db8::1"));
        assertEquals("2001:db8::1", VisitRecorder.cleanIp("[2001:db8::1]:443"));
        assertEquals(null, VisitRecorder.cleanIp("<script>"));
        assertEquals(null, VisitRecorder.cleanIp(""));
    }
}
