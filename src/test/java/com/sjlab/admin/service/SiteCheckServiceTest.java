package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class SiteCheckServiceTest {

    private static final SiteCheckService.SiteSpec ESTATE = new SiteCheckService.SiteSpec(
            "estate", "임장 노트", "https://sj-lab.co.kr/estate/",
            List.of("name=\"sj-lab-site\" content=\"estate\" || name=sj-lab-site content=estate"), true, "sj-lab-estate-web");
    private static final SiteCheckService.SiteSpec HUB = new SiteCheckService.SiteSpec(
            "hub", "허브", "https://sj-lab.co.kr/", List.of("bundle"), false, "sj-lab-hub");

    @Test
    void acceptsMarkerWithOrWithoutQuotes() {
        assertEquals("OK", SiteCheckService.judge(ESTATE, 200,
                "<meta name=\"sj-lab-site\" content=\"estate\" /><title>SJ 임장 노트</title>").status());
        // 운영 빌드는 속성 따옴표를 뗀다(2026-12-18)
        assertEquals("OK", SiteCheckService.judge(ESTATE, 200, "<meta name=sj-lab-site content=estate>").status());
    }

    @Test
    void hubPageOnSubSiteIsFallback() {
        String hubBody = "<title>SJ-LAB</title><script defer src=\"bundle.js\"></script>";
        assertEquals("HUB_FALLBACK", SiteCheckService.judge(ESTATE, 200, hubBody).status());
        // 허브 자신은 같은 본문이 정상이다
        assertEquals("OK", SiteCheckService.judge(HUB, 200, hubBody).status());
    }

    @Test
    void classifiesStatusCodesAndMissingMarkers() {
        assertEquals("NOT_FOUND", SiteCheckService.judge(ESTATE, 404, "").status());
        assertEquals("HTTP_ERROR", SiteCheckService.judge(ESTATE, 502, "Bad Gateway").status());
        SiteCheckService.Verdict v = SiteCheckService.judge(ESTATE, 200, "<title>다른 화면</title>");
        assertEquals("MARKER_MISSING", v.status());
        assertEquals(false, v.markers().get(0).get("found"));
    }

    @Test
    void picksSameHostBundleScript() {
        String body = "<script src=\"//dapi.kakao.com/v2/maps/sdk.js?appkey=x\"></script>"
                + "<script src=\"js/auth-gate.js?v=1\"></script>"
                + "<script defer src=bundle.js></script>";
        assertEquals("https://sj-lab.co.kr/estate/bundle.js",
                SiteCheckService.pickAsset("https://sj-lab.co.kr/estate/", body));
        // 번들이 없으면 같은 서버의 첫 스크립트
        assertEquals("http://localhost:4000/js/auth-gate.js?v=1",
                SiteCheckService.pickAsset("http://localhost:4000/",
                        "<script src=\"https://cdn.example.com/a.js\"></script><script src=\"js/auth-gate.js?v=1\"></script>"));
        assertNull(SiteCheckService.pickAsset("https://sj-lab.co.kr/", "<p>no script</p>"));
    }

    @Test
    void summarizesAlertsAndCertificate() {
        Map<String, Object> ok = item("허브", "OK", 120, 80L, "2026-12-22 10:00:00");
        Map<String, Object> slow = item("지도", "OK", 3500, 80L, "2026-12-23 09:00:00");
        slow.put("slow", true);
        Map<String, Object> gone = item("API 센터", "HUB_FALLBACK", 90, 5L, null);
        gone.put("message", "허브 화면이 나옵니다.");
        Map<String, Object> down = new LinkedHashMap<>();
        down.put("label", "임장 노트");
        down.put("status", "UNREACHABLE");
        down.put("message", "응답이 없습니다.");
        down.put("elapsed_ms", 10000L);

        Map<String, Object> r = SiteCheckService.summarize(List.of(ok, slow, gone, down), "2026-12-23 10:00:00");
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) r.get("summary");
        assertEquals(4, summary.get("total"));
        assertEquals(2, summary.get("ok"));
        // 응답 없는 사이트(http_status 없음)는 평균에서 뺀다
        assertEquals((120L + 3500L + 90L) / 3, summary.get("avg_elapsed_ms"));
        assertEquals(5L, summary.get("cert_days_left"));
        assertEquals("2026-12-23 09:00:00", summary.get("latest_deploy_at"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> alerts = (List<Map<String, Object>>) r.get("alerts");
        assertEquals(4, alerts.size());
        assertTrue(alerts.stream().anyMatch(a -> "danger".equals(a.get("level"))
                && String.valueOf(a.get("message")).contains("인증서")));
        assertTrue(alerts.stream().anyMatch(a -> String.valueOf(a.get("message")).startsWith("지도")
                && "warn".equals(a.get("level"))));
    }

    private static Map<String, Object> item(String label, String status, long ms, Long certDays, String lm) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("status", status);
        m.put("message", "정상입니다.");
        m.put("http_status", 200);
        m.put("elapsed_ms", ms);
        m.put("cert_days_left", certDays);
        m.put("cert_expires_at", "2027-01-01 00:00:00");
        m.put("last_modified", lm);
        return m;
    }
}
