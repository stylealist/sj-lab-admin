package com.sjlab.admin.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * 외부 연동 상태(2026-12-23 사용자 요청: 관리자 후보 3번).
 *
 * <p>TMAP · 카카오 · 공공데이터포털 · QFieldCloud 처럼 <b>키를 들고 밖을 부르는 곳</b>이 살아 있는지,
 * 오늘 얼마나 썼는지를 보여 준다. 키는 각 서비스의 Secret 에만 있어 이 서버가 직접 시험할 수 없으므로,
 * 서비스마다 메모리에 센 호출 기록({@code IntegrationMeter})을 <b>Eureka 로 서버를 하나하나 찾아</b>
 * {@code <context>/internal/integrations} 로 받아 합친다(게이트웨이는 그 주소를 404 로 막는다).
 *
 * <ul>
 *   <li>기록은 서버 메모리라 <b>서버를 다시 띄우면 0 부터</b>다. 그래서 "아직 부르지 않음" 을 문제로 보지 않는다.</li>
 *   <li>같은 서비스의 서버가 여럿이면 숫자는 더하고 시각은 가장 늦은 것을 쓴다. 우리 쪽 하루 한도는 서버마다
 *       따로 세므로 가장 많이 쓴 서버의 수(`cap_peak`)로 견준다.</li>
 *   <li>공공데이터 <b>수집</b>(scheduler)의 키는 여기 없다 — 수집 현황 탭의 마지막 적재 시각으로 본다.</li>
 * </ul>
 */
@Service
public class IntegrationStatusService implements DisposableBean {

    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));

    /** 서비스 쪽 기록기의 응답 판. 다르면 그 서버는 건너뛴다. */
    static final int FORMAT = 1;

    /** 오늘 실패가 이만큼 이상이고 비율이 아래 값을 넘으면 주의. */
    static final int FAIL_WARN_COUNT = 3;
    static final double FAIL_WARN_RATIO = 0.2;
    /** 우리 쪽 하루 한도의 이만큼을 넘으면 주의. */
    static final double CAP_WARN_RATIO = 0.8;

    /** 기록을 받을 서비스. 순서대로 화면에 선다. */
    record Source(String serviceId, String label, String path) {
    }

    static final List<Source> SOURCES = List.of(
            new Source("SJ-LAB-ESTATE", "임장 노트 서버", "/estate/internal/integrations"),
            new Source("SJ-LAB-AUTHSERVER", "중앙 인증 서버", "/auth/internal/integrations"),
            new Source("MAPSERVICE-REST", "시설물 관리 서버", "/map/internal/integrations"));

    /** 서버 하나에서 받은 것. {@code body} 가 null 이면 {@code error} 에 까닭이 있다. */
    record InstanceRead(Map<String, Object> body, String error) {
    }

    private final ObjectProvider<DiscoveryClient> discoveryClientProvider;
    private final RestTemplate restTemplate;
    private final ExecutorService refreshExecutor;
    private final ExecutorService pool;
    private final StaleCache<Map<String, Object>> cache = new StaleCache<>("외부 연동", 30_000L, 5 * 60_000L);

    public IntegrationStatusService(
            ObjectProvider<DiscoveryClient> discoveryClientProvider,
            @Qualifier("directRestTemplate") RestTemplate restTemplate,
            @Qualifier("adminRefreshExecutor") ExecutorService refreshExecutor) {
        this.discoveryClientProvider = discoveryClientProvider;
        this.restTemplate = restTemplate;
        this.refreshExecutor = refreshExecutor;
        this.pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "admin-integrations");
            t.setDaemon(true);
            return t;
        });
    }

    public Map<String, Object> getStatus(boolean refresh) {
        return cache.get(refresh, this::load, refreshExecutor);
    }

    @Override
    public void destroy() {
        pool.shutdownNow();
    }

    private Map<String, Object> load() {
        DiscoveryClient discovery = discoveryClientProvider.getIfAvailable();
        Map<String, List<CompletableFuture<InstanceRead>>> futures = new LinkedHashMap<>();
        Map<String, Integer> registered = new LinkedHashMap<>();
        for (Source source : SOURCES) {
            List<ServiceInstance> instances = instancesOf(discovery, source.serviceId());
            registered.put(source.serviceId(), instances.size());
            List<CompletableFuture<InstanceRead>> list = new ArrayList<>();
            for (ServiceInstance instance : instances) {
                list.add(CompletableFuture.supplyAsync(() -> read(instance, source.path()), pool));
            }
            futures.put(source.serviceId(), list);
        }
        Map<String, List<InstanceRead>> reads = new LinkedHashMap<>();
        for (Map.Entry<String, List<CompletableFuture<InstanceRead>>> e : futures.entrySet()) {
            List<InstanceRead> list = new ArrayList<>();
            for (CompletableFuture<InstanceRead> f : e.getValue()) {
                try {
                    list.add(f.get());
                } catch (Exception ex) {
                    list.add(new InstanceRead(null, "READ_FAILED"));
                }
            }
            reads.put(e.getKey(), list);
        }
        return summarize(reads, registered, discovery != null, System.currentTimeMillis());
    }

    private List<ServiceInstance> instancesOf(DiscoveryClient discovery, String serviceId) {
        if (discovery == null) return List.of();
        try {
            for (String name : discovery.getServices()) {
                if (name != null && name.toUpperCase(Locale.ROOT).equals(serviceId)) {
                    List<ServiceInstance> list = discovery.getInstances(name);
                    return list == null ? List.of() : list;
                }
            }
        } catch (Exception ignored) {
            // Eureka 를 못 읽으면 등록 없음과 같다
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private InstanceRead read(ServiceInstance instance, String path) {
        String url = instance.getUri().toString().replaceAll("/$", "") + path;
        try {
            ResponseEntity<Map> res = restTemplate.getForEntity(url, Map.class);
            Map<String, Object> body = res.getBody();
            if (body == null) return new InstanceRead(null, "EMPTY");
            return new InstanceRead(body, null);
        } catch (HttpStatusCodeException e) {
            // 404 = 아직 이 기능이 없는 판(배포 전)
            return new InstanceRead(null, e.getStatusCode().value() == 404 ? "OLD_VERSION" : "HTTP_" + e.getStatusCode().value());
        } catch (RestClientException e) {
            return new InstanceRead(null, "UNREACHABLE");
        }
    }

    /** 서버들에서 받은 것을 합쳐 화면용 응답을 만든다. DB · 네트워크 없이 시험한다. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> summarize(Map<String, List<InstanceRead>> reads, Map<String, Integer> registered,
            boolean discoveryReady, long now) {
        List<Map<String, Object>> services = new ArrayList<>();
        List<Map<String, Object>> items = new ArrayList<>();
        List<Map<String, Object>> alerts = new ArrayList<>();

        for (Source source : SOURCES) {
            List<InstanceRead> list = reads.getOrDefault(source.serviceId(), List.of());
            int instanceCount = registered.getOrDefault(source.serviceId(), 0);
            int readCount = 0;
            long startedMin = 0;
            Map<String, Integer> errors = new TreeMap<>();
            // 연동 이름 → 서버별 기록
            Map<String, List<Map<String, Object>>> byProvider = new LinkedHashMap<>();
            for (InstanceRead read : list) {
                if (read.body() == null || !(read.body().get("providers") instanceof List<?> providers)) {
                    errors.merge(read.error() == null ? "EMPTY" : read.error(), 1, Integer::sum);
                    continue;
                }
                if (toInt(read.body().get("format")) != FORMAT) {
                    errors.merge("FORMAT_MISMATCH", 1, Integer::sum);
                    continue;
                }
                readCount++;
                long started = toLong(read.body().get("started_ms"));
                if (started > 0 && (startedMin == 0 || started < startedMin)) startedMin = started;
                for (Object o : providers) {
                    if (o instanceof Map<?, ?> p && p.get("id") != null) {
                        byProvider.computeIfAbsent(String.valueOf(p.get("id")), k -> new ArrayList<>())
                                .add((Map<String, Object>) p);
                    }
                }
            }
            String status;
            String note;
            if (instanceCount == 0) {
                status = "NOT_REGISTERED";
                note = discoveryReady ? "Eureka 에 등록된 서버가 없습니다." : "Eureka 를 읽지 못했습니다.";
            } else if (readCount == instanceCount) {
                status = "OK";
                note = "서버 " + instanceCount + "대에서 기록을 받았습니다.";
            } else if (readCount > 0) {
                status = "PARTIAL";
                note = "서버 " + instanceCount + "대 중 " + readCount + "대에서만 받았습니다(" + reasonText(errors) + ").";
            } else {
                status = errors.containsKey("OLD_VERSION") && errors.size() == 1 ? "OLD_VERSION" : "DOWN";
                note = "OLD_VERSION".equals(status)
                        ? "이 기능이 없는 판이 떠 있습니다(배포 전)."
                        : "기록을 받지 못했습니다(" + reasonText(errors) + ").";
            }
            Map<String, Object> svc = new LinkedHashMap<>();
            svc.put("service_id", source.serviceId());
            svc.put("label", source.label());
            svc.put("instance_count", instanceCount);
            svc.put("read_count", readCount);
            svc.put("status", status);
            svc.put("note", note);
            svc.put("counting_since", startedMin == 0 ? null : KST_FMT.format(Instant.ofEpochMilli(startedMin)));
            services.add(svc);
            if ("PARTIAL".equals(status) || "DOWN".equals(status)) {
                alerts.add(alert("warn", source.label() + " · " + note));
            }

            for (Map.Entry<String, List<Map<String, Object>>> e : byProvider.entrySet()) {
                Map<String, Object> item = merge(e.getValue(), source, readCount, now);
                items.add(item);
                String tone = String.valueOf(item.get("tone"));
                if ("danger".equals(tone) || "warn".equals(tone)) {
                    alerts.add(alert(tone, item.get("label") + " · " + item.get("note")));
                }
            }
        }

        int ok = 0, warn = 0, danger = 0, idle = 0, off = 0;
        long callsToday = 0, failToday = 0;
        for (Map<String, Object> item : items) {
            switch (String.valueOf(item.get("tone"))) {
                case "ok" -> ok++;
                case "warn" -> warn++;
                case "danger" -> danger++;
                default -> {
                    if ("OFF".equals(item.get("state"))) off++;
                    else idle++;
                }
            }
            callsToday += toLong(item.get("calls_today"));
            failToday += toLong(item.get("fail_today"));
        }
        alerts.sort((a, b) -> Integer.compare(rank(String.valueOf(a.get("level"))), rank(String.valueOf(b.get("level")))));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", items.size());
        summary.put("ok", ok);
        summary.put("warn", warn);
        summary.put("danger", danger);
        summary.put("idle", idle);
        summary.put("off", off);
        summary.put("calls_today", callsToday);
        summary.put("fail_today", failToday);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checked_at", KST_FMT.format(Instant.ofEpochMilli(now)));
        out.put("discovery_ready", discoveryReady);
        out.put("summary", summary);
        out.put("services", services);
        out.put("items", items);
        out.put("alerts", alerts);
        out.put("not_covered", List.of(Map.of(
                "label", "공공데이터 수집 키(수집 배치)",
                "note", "수집 배치는 기록기를 달지 않았습니다. 수집 현황 탭의 마지막 적재 시각으로 봅니다.")));
        return out;
    }

    /** 같은 연동의 서버별 기록을 하나로 합치고 상태를 정한다. */
    static Map<String, Object> merge(List<Map<String, Object>> rows, Source source, int instances, long now) {
        Map<String, Object> first = rows.get(0);
        int configured = 0;
        long calls = 0, ok = 0, fail = 0, sumMs = 0, callsTotal = 0, failTotal = 0;
        long lastCall = 0, lastOk = 0, lastError = 0, blockedUntil = 0;
        String lastErrorCode = null, blockedCode = null;
        Integer lastHttp = null;
        Integer cap = null;
        long capPeak = 0;
        Map<String, Long> errors = new TreeMap<>();
        for (Map<String, Object> r : rows) {
            if (Boolean.TRUE.equals(r.get("configured"))) configured++;
            long c = toLong(r.get("calls_today"));
            calls += c;
            capPeak = Math.max(capPeak, c);
            ok += toLong(r.get("ok_today"));
            fail += toLong(r.get("fail_today"));
            sumMs += toLong(r.get("sum_ms_today"));
            callsTotal += toLong(r.get("calls_total"));
            failTotal += toLong(r.get("fail_total"));
            lastCall = Math.max(lastCall, toLong(r.get("last_call_ms")));
            lastOk = Math.max(lastOk, toLong(r.get("last_ok_ms")));
            long le = toLong(r.get("last_error_ms"));
            if (le > lastError) {
                lastError = le;
                lastErrorCode = r.get("last_error_code") == null ? null : String.valueOf(r.get("last_error_code"));
                lastHttp = r.get("last_http_status") == null ? null : toInt(r.get("last_http_status"));
            }
            long bu = toLong(r.get("blocked_until_ms"));
            if (bu > blockedUntil) {
                blockedUntil = bu;
                blockedCode = r.get("blocked_code") == null ? null : String.valueOf(r.get("blocked_code"));
            }
            if (r.get("daily_cap") != null) cap = toInt(r.get("daily_cap"));
            if (r.get("errors_today") instanceof Map<?, ?> m) {
                for (Map.Entry<?, ?> e : m.entrySet()) errors.merge(String.valueOf(e.getKey()), toLong(e.getValue()), Long::sum);
            }
        }

        // 상태 — 위에서부터 먼저 맞는 것
        String state;
        String tone;
        String note;
        boolean errorIsLatest = lastError > 0 && lastError >= lastOk;
        if (configured == 0) {
            state = "OFF";
            tone = "neutral";
            note = "키가 없어 이 기능이 꺼져 있습니다.";
        } else if (blockedUntil > now) {
            boolean key = "KEY_REJECTED".equals(blockedCode) || "CONFIG_ERROR".equals(blockedCode);
            state = "BLOCKED";
            tone = key ? "danger" : "warn";
            note = (key ? "키가 거절돼 " : "한도를 넘어 ") + KST_FMT.format(Instant.ofEpochMilli(blockedUntil)).substring(11, 16)
                    + "까지 부르지 않습니다.";
        } else if (errorIsLatest && ("KEY_REJECTED".equals(lastErrorCode) || "CONFIG_ERROR".equals(lastErrorCode))) {
            state = "KEY_ERROR";
            tone = "danger";
            note = "마지막 호출에서 " + codeText(lastErrorCode) + (lastHttp == null ? "" : "(HTTP " + lastHttp + ")") + ".";
        } else if (errorIsLatest && "QUOTA_EXCEEDED".equals(lastErrorCode)) {
            state = "QUOTA";
            tone = "warn";
            note = "상대 서비스가 한도를 넘었다고 답했습니다.";
        } else if (configured < instances) {
            state = "PARTIAL";
            tone = "warn";
            note = "서버 " + instances + "대 중 " + configured + "대에만 키가 있습니다.";
        } else if (cap != null && cap > 0 && capPeak >= cap) {
            state = "CAP_REACHED";
            tone = "warn";
            note = "우리 쪽 하루 한도(" + cap + "건)를 다 써 오늘은 더 부르지 않습니다.";
        } else if (errorIsLatest) {
            state = "DEGRADED";
            tone = "warn";
            note = "마지막 호출이 실패했습니다(" + codeText(lastErrorCode) + ").";
        } else if (fail >= FAIL_WARN_COUNT && calls > 0 && (double) fail / calls >= FAIL_WARN_RATIO) {
            state = "DEGRADED";
            tone = "warn";
            note = "오늘 " + calls + "번 중 " + fail + "번 실패했습니다.";
        } else if (cap != null && cap > 0 && capPeak >= cap * CAP_WARN_RATIO) {
            state = "CAP_NEAR";
            tone = "warn";
            note = "우리 쪽 하루 한도의 " + Math.round(capPeak * 100.0 / cap) + "% 를 썼습니다.";
        } else if (lastOk > 0) {
            state = "OK";
            tone = "ok";
            note = "마지막 호출이 성공했습니다.";
        } else {
            state = "IDLE";
            tone = "neutral";
            note = "서버가 뜬 뒤 아직 부르지 않았습니다.";
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", first.get("id"));
        m.put("service_id", source.serviceId());
        m.put("service_label", source.label());
        m.put("label", first.get("label"));
        m.put("vendor", first.get("vendor"));
        m.put("purpose", first.get("purpose"));
        m.put("state", state);
        m.put("tone", tone);
        m.put("note", note);
        m.put("configured", configured > 0);
        m.put("configured_instances", configured);
        m.put("instances", instances);
        m.put("daily_cap", cap);
        m.put("cap_peak", capPeak);
        m.put("calls_today", calls);
        m.put("ok_today", ok);
        m.put("fail_today", fail);
        m.put("avg_ms_today", calls == 0 ? null : Math.round((double) sumMs / calls));
        m.put("errors_today", errors);
        m.put("calls_total", callsTotal);
        m.put("fail_total", failTotal);
        m.put("last_call_at", time(lastCall));
        m.put("last_ok_at", time(lastOk));
        m.put("last_error_at", time(lastError));
        m.put("last_error_code", lastErrorCode);
        m.put("last_error_text", lastErrorCode == null ? null : codeText(lastErrorCode));
        m.put("last_http_status", lastHttp);
        m.put("blocked_until", blockedUntil > now ? time(blockedUntil) : null);
        m.put("blocked_code", blockedUntil > now ? blockedCode : null);
        return m;
    }

    static String codeText(String code) {
        if (code == null) return "알 수 없음";
        return switch (code) {
            case "KEY_REJECTED" -> "키가 거절됐습니다";
            case "CONFIG_ERROR" -> "앱 설정이 맞지 않습니다";
            case "QUOTA_EXCEEDED" -> "한도를 넘었습니다";
            case "UPSTREAM_ERROR" -> "상대 서버 오류";
            case "TIMEOUT" -> "시간 초과";
            case "NETWORK_ERROR" -> "연결 실패";
            default -> code;
        };
    }

    private static String reasonText(Map<String, Integer> errors) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Integer> e : errors.entrySet()) {
            String text = switch (e.getKey()) {
                case "OLD_VERSION" -> "기능 없는 판";
                case "UNREACHABLE" -> "응답 없음";
                case "FORMAT_MISMATCH" -> "응답 판이 다름";
                default -> e.getKey();
            };
            parts.add(text + " " + e.getValue() + "대");
        }
        return String.join(", ", parts);
    }

    private static Map<String, Object> alert(String level, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("message", message);
        return m;
    }

    private static int rank(String level) {
        return "danger".equals(level) ? 0 : "warn".equals(level) ? 1 : 2;
    }

    private static String time(long ms) {
        return ms <= 0 ? null : KST_FMT.format(Instant.ofEpochMilli(ms));
    }

    private static long toLong(Object v) {
        if (v instanceof Number n) return n.longValue();
        if (v instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static int toInt(Object v) {
        return (int) toLong(v);
    }
}
