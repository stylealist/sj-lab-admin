package com.sjlab.admin.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 운영 사이트 점검(2026-12-23 사용자 요청: 관리자 후보 2번 "운영 사이트 점검").
 *
 * <p>다섯 정적 사이트(허브 · 시설물 관리 지도 · API 센터 · 임장 노트 · 관리자)의 첫 화면을 받아 본다.
 * 판단은 {@code sj-lab/scripts/check-prod-sites.ps1} 과 같다.
 * <ul>
 *   <li>사이트마다 정해 둔 <b>표식</b>이 본문에 있어야 정상이다.</li>
 *   <li>하위 사이트 주소에서 <b>허브 화면</b>이 나오면 실패다. 세 사이트가 웹서버의 한 디렉터리를 나눠 써서
 *       허브 배포가 하위 폴더를 지운 적이 여러 번 있고, nginx SPA 폴백 때문에 그때도 404 가 아니라
 *       허브 화면이 200 으로 온다(docs/deploy-static-sites.md).</li>
 * </ul>
 * 스크립트에 없던 것 세 가지를 더 본다.
 * <ul>
 *   <li>첫 화면이 부르는 스크립트 파일 하나를 실제로 받아 본다. 첫 화면만 남고 번들이 빠지면 빈 화면이 된다.</li>
 *   <li>{@code Last-Modified} 로 마지막 배포 시각을 알린다(nginx 가 파일 수정 시각을 준다).</li>
 *   <li>https 인증서가 며칠 남았는지 본다. 21일 아래면 주의, 7일 아래면 위험이다.</li>
 * </ul>
 * 점검할 주소는 설정으로 바꾼다({@code admin.site-check.*}). 로컬은 각 개발 서버 주소를 본다(application-local.yml).
 */
@Service
public class SiteCheckService implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(SiteCheckService.class);
    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));
    private static final Pattern SCRIPT_SRC =
            Pattern.compile("<script\\b[^>]*?\\bsrc\\s*=\\s*[\"']?([^\"' >]+)", Pattern.CASE_INSENSITIVE);

    /** 하위 사이트 주소에서 이 글이 나오면 허브 화면이 대신 나온 것이다(허브 제목). */
    static final String HUB_ONLY_MARKER = "<title>SJ-LAB</title>";
    static final int CERT_WARN_DAYS = 21;
    static final int CERT_DANGER_DAYS = 7;
    static final long SLOW_MS = 3000;

    /**
     * 점검할 사이트. 표식은 " || " 로 여러 꼴을 적으면 그중 하나만 있어도 된다
     * (운영 빌드는 HTML 을 줄이며 속성 따옴표를 뗀다 — 2026-12-18 확인).
     */
    record SiteSpec(String id, String label, String url, List<String> markers, boolean subSite, String jenkinsJob) {
    }

    private final List<SiteSpec> sites;
    private final HttpClient client;
    private final ExecutorService pool;
    private final ExecutorService refreshExecutor;
    private final StaleCache<Map<String, Object>> cache = new StaleCache<>("사이트 점검", 60_000L, 10 * 60_000L);

    public SiteCheckService(
            @Value("${admin.site-check.hub-url:https://sj-lab.co.kr/}") String hubUrl,
            @Value("${admin.site-check.map-url:https://sj-lab.co.kr/map/}") String mapUrl,
            @Value("${admin.site-check.openapi-url:https://sj-lab.co.kr/openapi/}") String openapiUrl,
            @Value("${admin.site-check.estate-url:https://sj-lab.co.kr/estate/}") String estateUrl,
            @Value("${admin.site-check.admin-url:https://sj-lab.co.kr/admin/}") String adminUrl,
            @Qualifier("adminRefreshExecutor") ExecutorService refreshExecutor) {
        this.sites = List.of(
                new SiteSpec("hub", "허브", hubUrl, List.of("bundle"), false, "sj-lab-hub"),
                new SiteSpec("map", "시설물 관리(지도)", mapUrl, List.of("js/auth-gate.js", "openlayers/ol.js"), true, "sj-lab-mapservice"),
                new SiteSpec("openapi", "API 센터", openapiUrl, List.of("SJ-LAB OpenAPI"), true, "sj-lab-openapi-web"),
                new SiteSpec("estate", "임장 노트", estateUrl,
                        List.of("name=\"sj-lab-site\" content=\"estate\" || name=sj-lab-site content=estate"), true, "sj-lab-estate-web"),
                new SiteSpec("admin", "관리자 페이지", adminUrl,
                        List.of("name=\"sj-lab-site\" content=\"admin\" || name=sj-lab-site content=admin"), true, "sj-lab-admin-web"));
        // HTTP/1.1 로 고정한다. 기본값(HTTP/2)은 http:// 주소에 "Upgrade: h2c" 를 붙이는데, Node 개발 서버
        // (webpack dev server)가 그것을 웹소켓 업그레이드로 받아 연결을 붙잡아 10초 시간 초과가 났다(2026-12-23 로컬).
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.pool = Executors.newFixedThreadPool(5, r -> {
            Thread t = new Thread(r, "admin-sitecheck");
            t.setDaemon(true);
            return t;
        });
        this.refreshExecutor = refreshExecutor;
    }

    public Map<String, Object> getStatus(boolean refresh) {
        return cache.get(refresh, this::load, refreshExecutor);
    }

    /** 기동 직후와 5분마다 뒤에서 미리 점검해 둔다({@link AdminWarmup}). */
    public void warm() {
        cache.warm(this::load, refreshExecutor);
    }

    @Override
    public void destroy() {
        pool.shutdownNow();
    }

    private Map<String, Object> load() {
        List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>();
        for (SiteSpec spec : sites) {
            futures.add(CompletableFuture.supplyAsync(() -> check(spec), pool));
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (CompletableFuture<Map<String, Object>> f : futures) {
            items.add(f.join());
        }
        return summarize(items, KST_FMT.format(Instant.now()));
    }

    private Map<String, Object> check(SiteSpec spec) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", spec.id());
        item.put("label", spec.label());
        item.put("url", spec.url());
        item.put("jenkins_job", spec.jenkinsJob());
        long started = System.nanoTime();
        HttpResponse<byte[]> res;
        try {
            res = client.send(HttpRequest.newBuilder(URI.create(spec.url()))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", "sj-lab-admin-sitecheck")
                    .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (Exception e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            item.put("elapsed_ms", (System.nanoTime() - started) / 1_000_000);
            item.put("status", "UNREACHABLE");
            item.put("message", "응답이 없습니다(" + e.getClass().getSimpleName() + ").");
            return item;
        }
        long elapsed = (System.nanoTime() - started) / 1_000_000;
        String body = new String(res.body(), StandardCharsets.UTF_8);
        item.put("http_status", res.statusCode());
        item.put("elapsed_ms", elapsed);
        item.put("bytes", res.body().length);
        item.put("last_modified", res.headers().firstValue("Last-Modified").map(SiteCheckService::kst).orElse(null));
        fillCert(item, res);

        Verdict v = judge(spec, res.statusCode(), body);
        item.put("status", v.status());
        item.put("message", v.message());
        item.put("markers", v.markers());

        // 첫 화면이 부르는 스크립트 하나를 받아 본다. 첫 화면만 남고 번들이 빠졌을 때를 잡는다.
        if ("OK".equals(v.status())) {
            String asset = pickAsset(spec.url(), body);
            if (asset != null) {
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("url", asset);
                try {
                    HttpResponse<Void> ar = client.send(HttpRequest.newBuilder(URI.create(asset))
                            .timeout(Duration.ofSeconds(10))
                            .header("User-Agent", "sj-lab-admin-sitecheck")
                            .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                            HttpResponse.BodyHandlers.discarding());
                    a.put("http_status", ar.statusCode());
                    String type = ar.headers().firstValue("Content-Type").orElse("");
                    a.put("content_type", type);
                    boolean ok = ar.statusCode() == 200 && !type.toLowerCase(Locale.ROOT).contains("text/html");
                    a.put("ok", ok);
                    if (!ok) {
                        item.put("status", "ASSET_MISSING");
                        item.put("message", "첫 화면은 있지만 스크립트 파일을 받지 못했습니다(" + ar.statusCode()
                                + (type.contains("text/html") ? ", 대신 HTML 이 옴" : "") + "). 빈 화면이 뜰 수 있습니다.");
                    }
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    a.put("ok", false);
                    a.put("error", e.getClass().getSimpleName());
                }
                item.put("asset", a);
            }
        }
        if ("OK".equals(item.get("status")) && elapsed >= SLOW_MS) {
            item.put("slow", true);
        }
        return item;
    }

    record Verdict(String status, String message, List<Map<String, Object>> markers) {
    }

    /** 상태 코드와 본문으로 판정한다. 네트워크 없이 시험할 수 있게 따로 둔다. */
    static Verdict judge(SiteSpec spec, int httpStatus, String body) {
        List<Map<String, Object>> markers = new ArrayList<>();
        int found = 0;
        for (String m : spec.markers()) {
            boolean ok = false;
            for (String alt : m.split(" \\|\\| ")) {
                if (body.contains(alt)) {
                    ok = true;
                    break;
                }
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("marker", m.split(" \\|\\| ")[0]);
            row.put("found", ok);
            markers.add(row);
            if (ok) {
                found++;
            }
        }
        boolean hubShown = spec.subSite() && body.contains(HUB_ONLY_MARKER);
        if (httpStatus == 404) {
            return new Verdict("NOT_FOUND", "404 입니다. 배포 전이거나 파일이 지워졌습니다.", markers);
        }
        if (httpStatus != 200) {
            return new Verdict("HTTP_ERROR", "HTTP " + httpStatus + " 로 답했습니다.", markers);
        }
        if (hubShown) {
            return new Verdict("HUB_FALLBACK",
                    "이 주소에 허브 화면이 나옵니다. 사이트 파일이 지워졌을 수 있습니다(허브 배포가 하위 폴더를 지운 경우).", markers);
        }
        if (found < spec.markers().size()) {
            return new Verdict("MARKER_MISSING", "200 이지만 이 사이트의 표식이 없습니다. 다른 화면이 나오고 있을 수 있습니다.", markers);
        }
        return new Verdict("OK", "정상입니다.", markers);
    }

    /** 번들(bundle)이 들어간 스크립트를 먼저, 없으면 같은 서버의 첫 스크립트를 고른다. 다른 서버(지도 SDK 등)는 보지 않는다. */
    static String pickAsset(String pageUrl, String body) {
        URI base = URI.create(pageUrl);
        String first = null;
        Matcher m = SCRIPT_SRC.matcher(body);
        while (m.find()) {
            String src = m.group(1).trim();
            if (src.isEmpty() || src.startsWith("data:")) {
                continue;
            }
            URI u;
            try {
                u = base.resolve(src);
            } catch (Exception e) {
                continue;
            }
            if (u.getHost() == null || !u.getHost().equalsIgnoreCase(base.getHost()) || u.getPort() != base.getPort()) {
                continue;
            }
            String s = u.toString();
            if (s.contains("bundle")) {
                return s;
            }
            if (first == null) {
                first = s;
            }
        }
        return first;
    }

    private static void fillCert(Map<String, Object> item, HttpResponse<?> res) {
        Instant notAfter = res.sslSession().map(SiteCheckService::certNotAfter).orElse(null);
        if (notAfter != null) {
            item.put("cert_expires_at", KST_FMT.format(notAfter));
            item.put("cert_days_left", Duration.between(Instant.now(), notAfter).toDays());
        }
    }

    private static Instant certNotAfter(SSLSession session) {
        try {
            Certificate[] chain = session.getPeerCertificates();
            if (chain.length > 0 && chain[0] instanceof X509Certificate x) {
                return x.getNotAfter().toInstant();
            }
        } catch (Exception e) {
            log.debug("인증서를 읽지 못함: {}", e.getClass().getSimpleName());
        }
        return null;
    }

    private static String kst(String httpDate) {
        try {
            return KST_FMT.format(ZonedDateTime.parse(httpDate, DateTimeFormatter.RFC_1123_DATE_TIME));
        } catch (Exception e) {
            return httpDate;
        }
    }

    /** 사이트별 결과를 묶고 경고를 만든다. */
    static Map<String, Object> summarize(List<Map<String, Object>> items, String checkedAt) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked_at", checkedAt);
        result.put("ready", true);
        int ok = 0;
        long elapsedSum = 0;
        int elapsedN = 0;
        Long minCert = null;
        String certAt = null;
        String latestDeploy = null;
        List<Map<String, Object>> alerts = new ArrayList<>();
        for (Map<String, Object> it : items) {
            String status = String.valueOf(it.get("status"));
            if ("OK".equals(status)) {
                ok++;
            } else {
                alerts.add(alert("UNREACHABLE".equals(status) || "HUB_FALLBACK".equals(status)
                        || "ASSET_MISSING".equals(status) ? "danger" : "warn", it.get("label") + ": " + it.get("message")));
            }
            if (Boolean.TRUE.equals(it.get("slow"))) {
                alerts.add(alert("warn", it.get("label") + ": 첫 화면 응답이 " + it.get("elapsed_ms") + "ms 로 느립니다."));
            }
            if (it.get("http_status") != null && it.get("elapsed_ms") instanceof Number n) {
                elapsedSum += n.longValue();
                elapsedN++;
            }
            if (it.get("cert_days_left") instanceof Number d && (minCert == null || d.longValue() < minCert)) {
                minCert = d.longValue();
                certAt = String.valueOf(it.get("cert_expires_at"));
            }
            Object lm = it.get("last_modified");
            if (lm != null && (latestDeploy == null || String.valueOf(lm).compareTo(latestDeploy) > 0)) {
                latestDeploy = String.valueOf(lm);
            }
        }
        if (minCert != null && minCert < CERT_WARN_DAYS) {
            alerts.add(alert(minCert < CERT_DANGER_DAYS ? "danger" : "warn",
                    "https 인증서가 " + minCert + "일 뒤(" + certAt + ") 끝납니다. 갱신이 돌고 있는지 확인해 주세요."));
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", items.size());
        summary.put("ok", ok);
        summary.put("avg_elapsed_ms", elapsedN == 0 ? null : elapsedSum / elapsedN);
        summary.put("cert_days_left", minCert);
        summary.put("cert_expires_at", certAt);
        summary.put("latest_deploy_at", latestDeploy);
        result.put("summary", summary);
        result.put("items", items);
        result.put("alerts", alerts);
        return result;
    }

    private static Map<String, Object> alert(String level, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("message", message);
        return m;
    }
}
