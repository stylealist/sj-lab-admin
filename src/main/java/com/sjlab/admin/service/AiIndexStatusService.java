package com.sjlab.admin.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * 임장 노트 "비슷한 단지" 의 AI 색인 상태를 수집 현황 줄로 만든다(2026-12-24).
 *
 * <p>색인은 fast-api-ai 가 하루 한 번 DB 를 읽어 서버 메모리에 만든다. 표가 아니라서 지금까지 관리자 화면 어디에도
 * 보이지 않았다 — 색인이 실패해 비슷한 단지가 비어도 알 길이 없었다. Eureka 로 {@code FAST-API-AI} 서버를 찾아
 * {@code /fast-api-ai/similar/status} 를 받아 종류마다 한 줄을 낸다. DB 는 쓰지 않는다.
 *
 * <p>같은 AI 서버의 비교 요약(2026-12-28, {@code /fast-api-ai/compare/status})도 한 줄로 낸다. 나란히 비교 창의
 * "한눈에 보기" 문장을 이 서버 안의 작은 언어 모델(Qwen3 1.7B)이 다듬는데, 모델이 못 뜨면 표에서 뽑은 문장으로
 * 조용히 돌아가 화면만 봐서는 알 수 없다. 모델 상태 · 오늘 쓴 수 · 버린 수를 글로 보인다.
 *
 * <p>수집 현황({@code /admin/batches})의 캐시 안에서 불린다. 따로 담아 두지 않는다.
 */
@Service
public class AiIndexStatusService {

    static final String DOMAIN = "AI 분석";
    static final String SERVICE_ID = "FAST-API-AI";
    static final String STATUS_PATH = "/fast-api-ai/similar/status";
    static final String SOURCE = "fast-api-ai (매일 06:40 다시 만듦)";
    static final String COMPARE_PATH = "/fast-api-ai/compare/status";
    static final String COMPARE_SOURCE = "fast-api-ai (비교 창을 열 때 계산)";

    private final ObjectProvider<DiscoveryClient> discoveryClientProvider;
    private final RestTemplate restTemplate;

    public AiIndexStatusService(
            ObjectProvider<DiscoveryClient> discoveryClientProvider,
            @Qualifier("directRestTemplate") RestTemplate restTemplate) {
        this.discoveryClientProvider = discoveryClientProvider;
        this.restTemplate = restTemplate;
    }

    /** 수집 현황에 붙일 줄. 어떤 오류에도 한 줄 이상을 돌려준다(빈 목록이면 기능이 있는 줄도 모른다). */
    public List<Map<String, Object>> batchRows() {
        List<ServiceInstance> instances = instancesOf(discoveryClientProvider.getIfAvailable());
        if (instances.isEmpty()) {
            return List.of(unavailable("AI 서버가 Eureka 에 등록돼 있지 않습니다."));
        }
        String lastError = null;
        for (ServiceInstance instance : instances) {
            String baseUrl = instance.getUri().toString().replaceAll("/$", "");
            try {
                @SuppressWarnings("rawtypes")
                ResponseEntity<Map> res = restTemplate.getForEntity(baseUrl + STATUS_PATH, Map.class);
                @SuppressWarnings("unchecked")
                Map<String, Object> body = res.getBody();
                if (body != null) {
                    List<Map<String, Object>> rows = toRows(body);
                    rows.add(compareRowFrom(baseUrl));
                    return rows;
                }
                lastError = "빈 응답";
            } catch (HttpStatusCodeException e) {
                lastError = e.getStatusCode().value() == 404
                        ? "비슷한 단지 기능이 없는 판입니다(배포 전)."
                        : "HTTP " + e.getStatusCode().value();
            } catch (RestClientException e) {
                lastError = "AI 서버에 닿지 않습니다.";
            }
        }
        return List.of(unavailable(lastError));
    }

    /** 같은 AI 서버에서 비교 요약 상태를 받아 한 줄로 만든다. 실패해도 줄은 낸다. */
    private Map<String, Object> compareRowFrom(String baseUrl) {
        try {
            @SuppressWarnings("rawtypes")
            ResponseEntity<Map> res = restTemplate.getForEntity(baseUrl + COMPARE_PATH, Map.class);
            @SuppressWarnings("unchecked")
            Map<String, Object> body = res.getBody();
            return body == null ? compareUnavailable("빈 응답") : compareRow(body);
        } catch (HttpStatusCodeException e) {
            return compareUnavailable(e.getStatusCode().value() == 404
                    ? "비교 요약 기능이 없는 판입니다(배포 전)."
                    : "HTTP " + e.getStatusCode().value());
        } catch (RestClientException e) {
            return compareUnavailable("AI 서버에 닿지 않습니다.");
        }
    }

    /**
     * 비교 요약 상태 응답을 줄로 바꾼다. 네트워크 없이 시험한다.
     *
     * <p>표에서 뽑은 문장은 모델 없이도 늘 나오므로, 모델이 꺼져 있거나 뜨는 중이어도 줄은 {@code OK} 다.
     * 모델이 멈췄을 때(뜨기 실패 · 꺼짐 · 파일 없음)만 {@code ERROR} 로 올려 눈에 띄게 한다 — 그때 화면은
     * 아무 말 없이 표 문장만 보인다.
     */
    static Map<String, Object> compareRow(Map<String, Object> body) {
        Map<String, Object> row = compareBase();
        long summaries = body.get("summaries_today") instanceof Number n ? n.longValue() : 0L;
        row.put("row_count", summaries);
        row.put("last_updated_at", blankToNull(str(body.get("last_summary_at"))));
        Object llm = body.get("llm");
        String reason = llm instanceof Map<?, ?> m ? str(m.get("reason")) : "";
        boolean broken = "START_FAILED".equals(reason) || "EXITED".equals(reason)
                || "BINARY_MISSING".equals(reason) || "MODEL_MISSING".equals(reason)
                || "PORT_IN_USE".equals(reason);
        row.put("status", broken ? "ERROR" : "OK");
        row.put("note", "오늘 만든 요약 수" + compareLlmNote(llm));
        return row;
    }

    /** 언어 모델 상태 한 마디. 옛 판 AI 서버에는 {@code llm} 이 없다. */
    static String compareLlmNote(Object llm) {
        if (!(llm instanceof Map<?, ?> m)) {
            return "";
        }
        String reason = str(m.get("reason"));
        if (Boolean.TRUE.equals(m.get("ready"))) {
            long used = m.get("used_today") instanceof Number n ? n.longValue() : 0L;
            long calls = m.get("calls_today") instanceof Number n ? n.longValue() : 0L;
            long failed = m.get("failed_today") instanceof Number n ? n.longValue() : 0L;
            long skipped = m.get("skipped_today") instanceof Number n ? n.longValue() : 0L;
            String avg = m.get("avg_ms_today") instanceof Number n && calls > 0
                    ? String.format(Locale.ROOT, " · 평균 %.1f초", n.doubleValue() / 1000.0) : "";
            return " · 언어 모델 준비 · 오늘 " + calls + "번 물어 " + used + "번 씀"
                    + (failed > 0 ? " · 검사에 걸려 버림 " + failed : "")
                    + (skipped > 0 ? " · 바빠서 건너뜀 " + skipped : "") + avg;
        }
        return switch (reason) {
            case "DISABLED" -> " · 언어 모델 꺼둠(표 문장만)";
            case "STARTING", "WARMING_UP", "NOT_STARTED" -> " · 언어 모델 뜨는 중(" + reason + ")";
            default -> " · 언어 모델 없음" + (reason.isEmpty() ? "" : " (" + reason + ")") + " · 표 문장만 나감";
        };
    }

    private static Map<String, Object> compareUnavailable(String note) {
        Map<String, Object> row = compareBase();
        row.put("note", note == null ? "" : note);
        return row;
    }

    private static Map<String, Object> compareBase() {
        Map<String, Object> row = base(COMPARE_PATH, "비교 요약 · 언어 모델");
        row.put("source", COMPARE_SOURCE);
        return row;
    }

    /** 색인 상태 응답을 줄로 바꾼다. 네트워크 없이 시험한다. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> toRows(Map<String, Object> body) {
        Object types = body.get("types");
        List<Map<String, Object>> rows = new ArrayList<>();
        if (types instanceof List<?> list && !list.isEmpty()) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    rows.add(typeRow((Map<String, Object>) m));
                }
            }
        } else {
            // 2026-12-24 오전 판은 아파트 하나만 맨 위에 담아 보냈다.
            rows.add(typeRow(body));
        }
        return rows;
    }

    private static Map<String, Object> typeRow(Map<String, Object> t) {
        String type = str(t.get("type"));
        if (type.isEmpty()) {
            type = str(t.get("property_type"));
        }
        if (type.isEmpty()) {
            type = "apt";
        }
        String label = str(t.get("label"));
        Map<String, Object> row = base(STATUS_PATH + " · " + type,
                "비슷한 단지 색인 · " + (label.isEmpty() ? type : label));
        boolean ready = Boolean.TRUE.equals(t.get("ready"));
        boolean building = Boolean.TRUE.equals(t.get("building"));
        long complexes = t.get("complexes") instanceof Number n ? n.longValue() : 0L;
        row.put("row_count", complexes);
        row.put("last_updated_at", blankToNull(str(t.get("built_at"))));
        if (ready) {
            row.put("status", complexes > 0 ? "OK" : "EMPTY");
            Object seconds = t.get("build_seconds");
            String took = seconds instanceof Number n ? String.format(Locale.ROOT, " · %.0f초 걸림", n.doubleValue()) : "";
            row.put("note", (building ? "다시 만드는 중 · " : "") + "견줄 수 있는 단지 수" + took);
        } else if (building) {
            row.put("status", "EMPTY");
            row.put("note", "색인을 만드는 중입니다");
        } else {
            row.put("status", "ERROR");
            String reason = str(t.get("reason"));
            row.put("note", "색인 없음" + (reason.isEmpty() ? "" : " (" + reason + ")"));
        }
        return row;
    }

    private static Map<String, Object> unavailable(String note) {
        Map<String, Object> row = base(STATUS_PATH, "비슷한 단지 색인");
        row.put("note", note == null ? "" : note);
        return row;
    }

    private static Map<String, Object> base(String tableName, String label) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("domain", DOMAIN);
        row.put("table_name", tableName);
        row.put("label", label);
        row.put("source", SOURCE);
        row.put("estimated", false);
        row.put("row_count", 0L);
        row.put("last_updated_at", null);
        row.put("status", "UNAVAILABLE");
        row.put("note", "");
        return row;
    }

    private static List<ServiceInstance> instancesOf(DiscoveryClient discovery) {
        if (discovery == null) {
            return List.of();
        }
        try {
            for (String name : discovery.getServices()) {
                if (name != null && name.toUpperCase(Locale.ROOT).equals(SERVICE_ID)) {
                    List<ServiceInstance> list = discovery.getInstances(name);
                    return list == null ? List.of() : list;
                }
            }
        } catch (Exception ignored) {
            // Eureka 를 못 읽으면 등록 없음과 같다
        }
        return List.of();
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
