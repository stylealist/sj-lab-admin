package com.sjlab.admin.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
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
 * Eureka 서비스 레지스트리 및 경량 HTTP 확인으로 플랫폼 각 서버의 가동 상태를 점검한다.
 *
 * <p>짧은 캐시(15초)를 두어 화면 새로고침마다 모든 서비스에 요청이 몰리지 않게 한다.
 */
@Service
public class ServiceStatusService {

    private static final long CACHE_TTL_MS = 15_000L;
    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));

    private static final List<ServiceSpec> KNOWN_SERVICES = List.of(
            new ServiceSpec("APIGATEWAY-SERVICE", "API 게이트웨이", "인프라", "/check", true),
            new ServiceSpec("SJ-LAB-AUTHSERVER", "중앙 인증 서버", "인프라", "/auth/login.html", true),
            new ServiceSpec("MAPSERVICE-REST", "시설물 관리 서버", "포트폴리오", "/map/check", true),
            new ServiceSpec("SJ-LAB-ESTATE", "임장 노트 서버", "포트폴리오", "/estate/status", true),
            new ServiceSpec("SJ-LAB-OPENAPI", "공개 API 서버", "API", "/open-api/catalog", true),
            new ServiceSpec("SJ-LAB-ADMIN", "관리자 서버", "관리", "/admin/status", true),
            new ServiceSpec("SJ-LAB-SCHEDULER", "공공데이터 수집 배치", "배치", "/scheduler/actuator/health", false),
            new ServiceSpec("FAST-API-AI", "AI 마이크로서비스", "확장", "/fast-api-ai/health", false)
    );

    private final ObjectProvider<DiscoveryClient> discoveryClientProvider;
    private final RestTemplate directRestTemplate;

    /** 만료돼도 5분 안이면 담아 둔 값을 먼저 주고 뒤에서 다시 점검한다(2026-12-22). */
    private final StaleCache<Map<String, Object>> cache =
            new StaleCache<>("서비스 상태", CACHE_TTL_MS, 5 * 60_000L);
    private final Executor refreshExecutor;

    public ServiceStatusService(
            ObjectProvider<DiscoveryClient> discoveryClientProvider,
            @Qualifier("directRestTemplate") RestTemplate directRestTemplate,
            @Qualifier("adminRefreshExecutor") Executor refreshExecutor) {
        this.refreshExecutor = refreshExecutor;
        this.discoveryClientProvider = discoveryClientProvider;
        this.directRestTemplate = directRestTemplate;
    }

    public Map<String, Object> getServiceStatuses(boolean refresh) {
        return cache.get(refresh, this::collectStatuses, refreshExecutor);
    }

    private Map<String, Object> collectStatuses() {
        DiscoveryClient discoveryClient = discoveryClientProvider.getIfAvailable();
        Map<String, String> registeredByUpper = new LinkedHashMap<>();
        boolean discoveryReady = false;
        if (discoveryClient != null) {
            try {
                List<String> names = discoveryClient.getServices();
                discoveryReady = true;
                for (String name : names) {
                    if (name != null) {
                        registeredByUpper.put(name.toUpperCase(Locale.ROOT), name);
                    }
                }
            } catch (Exception ignored) {
                discoveryReady = false;
            }
        }

        List<Map<String, Object>> items = new ArrayList<>();
        Set<String> handled = new LinkedHashSet<>();

        int upCount = 0;
        int downCount = 0;
        int optionalDownCount = 0;

        for (ServiceSpec spec : KNOWN_SERVICES) {
            handled.add(spec.serviceId);
            String actualName = registeredByUpper.get(spec.serviceId);
            List<ServiceInstance> instances =
                    actualName != null && discoveryClient != null
                            ? safeInstances(discoveryClient, actualName)
                            : List.of();
            Map<String, Object> row = buildServiceRow(spec, instances);
            items.add(row);
            String state = String.valueOf(row.get("status"));
            if ("UP".equals(state)) {
                upCount++;
            } else if (spec.required) {
                downCount++;
            } else {
                optionalDownCount++;
            }
        }

        // 미리 정한 목록 밖의 추가 등록 서비스도 빠뜨리지 않고 표시한다.
        for (Map.Entry<String, String> entry : registeredByUpper.entrySet()) {
            if (handled.contains(entry.getKey())) {
                continue;
            }
            List<ServiceInstance> instances =
                    discoveryClient != null ? safeInstances(discoveryClient, entry.getValue()) : List.of();
            ServiceSpec extra = new ServiceSpec(entry.getKey(), entry.getValue(), "기타", "", false);
            Map<String, Object> row = buildServiceRow(extra, instances);
            items.add(row);
            if ("UP".equals(row.get("status"))) {
                upCount++;
            } else {
                optionalDownCount++;
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", items.size());
        summary.put("up", upCount);
        summary.put("down", downCount);
        summary.put("optional_down", optionalDownCount);
        summary.put("discovery_ready", discoveryReady);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked_at", KST_FMT.format(Instant.now()));
        result.put("summary", summary);
        result.put("items", items);
        return result;
    }

    private Map<String, Object> buildServiceRow(ServiceSpec spec, List<ServiceInstance> instances) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("service_id", spec.serviceId);
        row.put("label", spec.label);
        row.put("group", spec.group);
        row.put("required", spec.required);
        row.put("instance_count", instances.size());

        List<Map<String, Object>> instanceViews = new ArrayList<>();
        for (ServiceInstance inst : instances) {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("instance_id", inst.getInstanceId());
            info.put("host", inst.getHost());
            info.put("port", inst.getPort());
            instanceViews.add(info);
        }
        row.put("instances", instanceViews);

        // 자기 자신은 루프백 호출 없이 즉시 정상으로 표기한다.
        if ("SJ-LAB-ADMIN".equals(spec.serviceId)) {
            row.put("status", "UP");
            row.put("http_status", 200);
            row.put("elapsed_ms", 0L);
            row.put("note", instances.isEmpty() ? "현재 응답 중 (Eureka 등록 대기)" : "정상 응답");
            return row;
        }

        if (instances.isEmpty()) {
            row.put("status", "DOWN");
            row.put("http_status", null);
            row.put("elapsed_ms", null);
            row.put("note", spec.required ? "Eureka 에 등록된 인스턴스 없음" : "미기동 (선택 서비스)");
            return row;
        }

        if (spec.probePath == null || spec.probePath.isEmpty()) {
            row.put("status", "UP");
            row.put("http_status", null);
            row.put("elapsed_ms", null);
            row.put("note", "Eureka 등록 확인");
            return row;
        }

        ServiceInstance target = instances.get(0);
        String url = target.getUri().toString().replaceAll("/$", "") + spec.probePath;
        long start = System.nanoTime();
        try {
            ResponseEntity<String> res = directRestTemplate.getForEntity(url, String.class);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            row.put("status", res.getStatusCode().is2xxSuccessful() ? "UP" : "DEGRADED");
            row.put("http_status", res.getStatusCode().value());
            row.put("elapsed_ms", elapsedMs);
            row.put("note", "정상 응답");
        } catch (HttpStatusCodeException e) {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            int code = e.getStatusCode().value();
            // 5xx 가 아니면 서버 프로세스는 살아 응답한 상태다.
            row.put("status", code >= 500 ? "DEGRADED" : "UP");
            row.put("http_status", code);
            row.put("elapsed_ms", elapsedMs);
            row.put("note", "HTTP " + code + " 응답");
        } catch (RestClientException e) {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            row.put("status", "DEGRADED");
            row.put("http_status", null);
            row.put("elapsed_ms", elapsedMs);
            row.put("note", "Eureka 등록됨 · 응답 확인 실패 (" + e.getClass().getSimpleName() + ")");
        }
        return row;
    }

    private List<ServiceInstance> safeInstances(DiscoveryClient client, String name) {
        try {
            List<ServiceInstance> list = client.getInstances(name);
            return list == null ? List.of() : list;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static final class ServiceSpec {
        private final String serviceId;
        private final String label;
        private final String group;
        private final String probePath;
        private final boolean required;

        private ServiceSpec(
                String serviceId, String label, String group, String probePath, boolean required) {
            this.serviceId = serviceId;
            this.label = label;
            this.group = group;
            this.probePath = probePath;
            this.required = required;
        }
    }
}
