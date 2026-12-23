package com.sjlab.admin.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.sjlab.admin.service.KubeClient.KubeApiException;
import java.math.BigDecimal;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.netflix.eureka.EurekaServiceInstance;
import org.springframework.stereotype.Service;

/**
 * 배포 · 가동 현황(2026-12-23 사용자 요청: 관리자 후보 4번 "서비스 판 · 가동 시간").
 *
 * <p>서비스마다 지금 떠 있는 판(이미지 태그) · 언제 떴는지 · 몇 번 다시 시작했는지 · 마지막으로 왜 꺼졌는지
 * (OOMKilled 등) · 메모리를 한도의 몇 % 쓰는지를 쿠버네티스 API 에서 읽는다. 같은 날 운영 노드가 메모리 부족으로
 * 멈췄고 관리자 서버 배포가 몇 번 멈췄는데 관리자 페이지에서는 알 길이 없었다.
 *
 * <p>클러스터 밖(로컬)이거나 권한이 없으면 Eureka 에 등록된 시각만으로 가동 시간을 보여 준다({@code source=eureka}).
 * DB 는 쓰지 않는다.
 *
 * <p><b>파드 목록에는 환경변수 값까지 함께 온다.</b> 여기서는 정해 둔 칸만 골라 담고 env 는 절대 응답에 옮기지 않는다.
 */
@Service
public class DeployStatusService {

    private static final Logger log = LoggerFactory.getLogger(DeployStatusService.class);
    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));

    static final long RECENT_MS = 24L * 60 * 60 * 1000;
    static final double MEM_WARN = 0.85;
    static final double MEM_DANGER = 0.95;
    static final long PENDING_WARN_MS = 5L * 60 * 1000;

    /** 이 상태로 기다리고 있으면 저절로 풀리지 않는다. */
    private static final Set<String> BAD_WAITING = Set.of(
            "CrashLoopBackOff", "ImagePullBackOff", "ErrImagePull", "CreateContainerConfigError",
            "CreateContainerError", "InvalidImageName", "RunContainerError");

    /** 이름에 이 글이 들어 있으면 이 이름으로 보여 준다(위에서부터 먼저 맞는 것). */
    private static final String[][] LABEL_RULES = {
            {"qfieldsync", "QField 동기화 워커"},
            {"apigateway", "API 게이트웨이"},
            {"gateway", "API 게이트웨이"},
            {"discovery", "Eureka 디스커버리"},
            {"mapservice-rest", "시설물 관리 서버"},
            {"sj-lab-admin", "관리자 서버"},
            {"authserver", "중앙 인증 서버"},
            {"estate", "임장 노트 서버"},
            {"openapi", "공개 API 서버"},
            {"scheduler", "공공데이터 수집 배치"},
            {"fast-api", "AI 마이크로서비스"},
            {"geoserver", "GeoServer"},
            {"jenkins", "Jenkins"},
            {"webserver", "웹서버(nginx)"},
            {"nginx", "웹서버(nginx)"},
            {"qfield", "QFieldCloud"},
            {"redis", "Redis"},
    };

    private final KubeClient kube;
    private final ObjectProvider<DiscoveryClient> discoveryClientProvider;
    private final Executor refreshExecutor;
    private final StaleCache<Map<String, Object>> cache = new StaleCache<>("배포 · 가동", 20_000L, 5 * 60_000L);

    public DeployStatusService(
            KubeClient kube,
            ObjectProvider<DiscoveryClient> discoveryClientProvider,
            @Qualifier("adminRefreshExecutor") Executor refreshExecutor) {
        this.kube = kube;
        this.discoveryClientProvider = discoveryClientProvider;
        this.refreshExecutor = refreshExecutor;
    }

    public Map<String, Object> getStatus(boolean refresh) {
        return cache.get(refresh, this::load, refreshExecutor);
    }

    private Map<String, Object> load() {
        Instant now = Instant.now();
        if (!kube.inCluster()) {
            return fallback(now, "NOT_IN_CLUSTER",
                    "클러스터 밖(로컬)에서 돌고 있어 쿠버네티스 정보를 읽지 않았습니다. Eureka 에 등록된 시각만 보여 줍니다.");
        }
        String ns = URLEncoder.encode(kube.namespace(), StandardCharsets.UTF_8);
        JsonNode pods;
        try {
            pods = kube.get("/api/v1/namespaces/" + ns + "/pods");
        } catch (KubeApiException e) {
            if (e.status() == 401 || e.status() == 403) {
                return fallback(now, "NO_PERMISSION",
                        "관리자 서버에 파드를 읽을 권한이 없습니다. sj-lab-admin 차트의 Role 이 적용됐는지 확인해 주세요. 그동안 Eureka 등록 시각만 보여 줍니다.");
            }
            log.warn("쿠버네티스 파드 목록을 읽지 못했습니다: {}", e.getMessage());
            return fallback(now, "API_FAILED",
                    "쿠버네티스 API 에 묻지 못했습니다(" + e.getMessage() + "). 그동안 Eureka 등록 시각만 보여 줍니다.");
        }
        List<String> failed = new ArrayList<>();
        JsonNode deploys = optional("/apis/apps/v1/namespaces/" + ns + "/deployments", "deployments", failed);
        JsonNode sets = optional("/apis/apps/v1/namespaces/" + ns + "/statefulsets", "statefulsets", failed);
        JsonNode metrics = null;
        try {
            metrics = kube.get("/apis/metrics.k8s.io/v1beta1/namespaces/" + ns + "/pods");
        } catch (KubeApiException e) {
            // metrics-server 가 없거나 권한이 없다. 메모리 사용량만 빈다.
        }
        Map<String, Object> body = summarize(pods, deploys, sets, metrics, now);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked_at", KST_FMT.format(now));
        result.put("source", "kubernetes");
        result.put("ready", true);
        result.put("reason", "READY");
        result.put("namespace", kube.namespace());
        result.put("metrics_ready", metrics != null);
        result.put("failed_parts", failed);
        result.putAll(body);
        return result;
    }

    private JsonNode optional(String path, String part, List<String> failed) {
        try {
            return kube.get(path);
        } catch (KubeApiException e) {
            failed.add(part);
            return null;
        }
    }

    // ------------------------------------------------------------------ 쿠버네티스 응답 → 화면 값

    /** DB · 네트워크 없이 시험할 수 있게 JSON 만 받아 정리한다. */
    static Map<String, Object> summarize(JsonNode pods, JsonNode deploys, JsonNode sets, JsonNode metrics, Instant now) {
        Map<String, Map<String, Long>> usage = metricsByPod(metrics);

        List<Workload> workloads = new ArrayList<>();
        for (JsonNode d : items(deploys)) {
            workloads.add(Workload.from(d, "Deployment"));
        }
        for (JsonNode s : items(sets)) {
            workloads.add(Workload.from(s, "StatefulSet"));
        }
        Map<String, Workload> loose = new LinkedHashMap<>();
        for (JsonNode p : items(pods)) {
            PodView pod = PodView.from(p, usage);
            if ("Succeeded".equals(pod.phase)) {
                continue; // 끝난 일회성 작업
            }
            Workload owner = null;
            for (Workload w : workloads) {
                if (w.matches(pod.labels)) {
                    owner = w;
                    break;
                }
            }
            if (owner == null) {
                String key = looseName(pod);
                owner = loose.computeIfAbsent(key, k -> Workload.loose(k));
            }
            owner.pods.add(pod);
        }
        workloads.addAll(loose.values());

        List<Map<String, Object>> alerts = new ArrayList<>();
        List<Map<String, Object>> items = new ArrayList<>();
        for (Workload w : workloads) {
            items.add(w.toItem(now, alerts));
        }
        items.sort(Comparator.comparingInt((Map<String, Object> m) -> severity(String.valueOf(m.get("status"))))
                .thenComparing(m -> String.valueOf(m.get("name"))));
        alerts.sort(Comparator.comparingInt(a -> "danger".equals(a.get("level")) ? 0 : "warn".equals(a.get("level")) ? 1 : 2));

        Map<String, Object> summary = new LinkedHashMap<>();
        int ok = 0;
        int warn = 0;
        int danger = 0;
        int livePods = 0;
        int readyPods = 0;
        int rolling = 0;
        int stuck = 0;
        int restarts = 0;
        int recentRestart = 0;
        int oom = 0;
        int evicted = 0;
        long memUsed = 0;
        long memLimit = 0;
        long memUsedLimited = 0;
        boolean anyUsed = false;
        boolean anyUsedLimited = false;
        Instant latest = null;
        String latestName = null;
        List<String> noLimit = new ArrayList<>();
        for (Map<String, Object> it : items) {
            String st = String.valueOf(it.get("status"));
            if ("DANGER".equals(st)) {
                danger++;
            } else if ("WARN".equals(st)) {
                warn++;
            } else if ("OK".equals(st)) {
                ok++;
            }
            livePods += intOf(it.get("pod_count"));
            readyPods += intOf(it.get("ready_count"));
            if ("ROLLING".equals(it.get("rollout"))) {
                rolling++;
            }
            if ("STUCK".equals(it.get("rollout"))) {
                stuck++;
            }
            restarts += intOf(it.get("restarts"));
            if (Boolean.TRUE.equals(it.get("restarted_recently"))) {
                recentRestart++;
            }
            if (Boolean.TRUE.equals(it.get("oom_recently"))) {
                oom++;
            }
            evicted += intOf(it.get("evicted_count"));
            if (it.get("memory_used_bytes") instanceof Long u) {
                memUsed += u;
                anyUsed = true;
            }
            if (it.get("memory_limit_bytes") instanceof Long l) {
                memLimit += l;
                if (it.get("memory_used_bytes") instanceof Long u) {
                    memUsedLimited += u;
                    anyUsedLimited = true;
                }
            } else if (intOf(it.get("pod_count")) > 0) {
                noLimit.add(displayName(it));
            }
            Instant started = parseKst(it.get("started_at"));
            if (started != null && (latest == null || started.isAfter(latest))) {
                latest = started;
                latestName = displayName(it);
            }
        }
        summary.put("workloads", items.size());
        summary.put("ok", ok);
        summary.put("warn", warn);
        summary.put("danger", danger);
        summary.put("pods", livePods);
        summary.put("ready_pods", readyPods);
        summary.put("rolling", rolling);
        summary.put("stuck", stuck);
        summary.put("restarts_total", restarts);
        summary.put("restarted_recently", recentRestart);
        summary.put("oom_recently", oom);
        summary.put("evicted", evicted);
        summary.put("memory_used_bytes", anyUsed ? memUsed : null);
        summary.put("memory_limit_bytes", memLimit > 0 ? memLimit : null);
        // 한도가 있는 서비스만 더한 사용량(한도 합계와 견줄 때 쓴다). 한도 없는 DB · Jenkins 까지 더하면 100% 를 넘는다.
        summary.put("memory_used_limited_bytes", anyUsedLimited ? memUsedLimited : null);
        summary.put("no_limit", noLimit);
        summary.put("latest_start_at", latest == null ? null : KST_FMT.format(latest));
        summary.put("latest_start_name", latestName);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("summary", summary);
        out.put("alerts", alerts);
        out.put("items", items);
        return out;
    }

    private static int severity(String status) {
        return switch (status) {
            case "DANGER" -> 0;
            case "WARN" -> 1;
            case "OK" -> 2;
            default -> 3;
        };
    }

    private static String displayName(Map<String, Object> item) {
        Object label = item.get("label");
        return label != null ? String.valueOf(label) : String.valueOf(item.get("name"));
    }

    /** 어느 Deployment · StatefulSet 에도 안 걸린 파드는 app 이름표(없으면 파드 이름에서 뒤 꼬리를 뗀 값)로 묶는다. */
    private static String looseName(PodView pod) {
        for (String key : List.of("app", "app.kubernetes.io/name", "k8s-app", "job-name")) {
            String v = pod.labels.get(key);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        String n = pod.name;
        return n.replaceAll("-[a-z0-9]{8,10}-[a-z0-9]{5}$", "").replaceAll("-[a-z0-9]{5}$", "");
    }

    static String labelFor(String name) {
        if (name == null) {
            return null;
        }
        String n = name.toLowerCase(Locale.ROOT);
        if (n.contains("postgres")) {
            return n.contains("qfield") ? "QFieldCloud DB" : "sjlab DB";
        }
        for (String[] rule : LABEL_RULES) {
            if (n.contains(rule[0])) {
                return rule[1];
            }
        }
        return null;
    }

    /** 이미지 주소에서 저장소 이름과 태그만 뗀다. 레지스트리 주소는 응답에 싣지 않는다. */
    static String[] splitImage(String image) {
        if (image == null || image.isBlank()) {
            return new String[] {null, null};
        }
        String ref = image.trim();
        String digest = null;
        int at = ref.indexOf('@');
        if (at >= 0) {
            digest = ref.substring(at + 1);
            ref = ref.substring(0, at);
        }
        int slash = ref.lastIndexOf('/');
        int colon = ref.lastIndexOf(':');
        String tag = null;
        if (colon > slash) {
            tag = ref.substring(colon + 1);
            ref = ref.substring(0, colon);
        }
        String repo = ref.substring(ref.lastIndexOf('/') + 1);
        if (tag == null) {
            if (digest != null) {
                String hex = digest.contains(":") ? digest.substring(digest.indexOf(':') + 1) : digest;
                tag = "@" + hex.substring(0, Math.min(12, hex.length()));
            } else {
                tag = "latest";
            }
        }
        return new String[] {repo, tag};
    }

    /** 쿠버네티스 수량(예: 512Mi, 1Gi, 245332Ki, 1e9)을 바이트로. 읽지 못하면 null. */
    static Long parseQuantity(String q) {
        if (q == null || q.isBlank()) {
            return null;
        }
        String s = q.trim();
        long mult = 1;
        boolean milli = false;
        String[][] binary = {{"Ki", "1"}, {"Mi", "2"}, {"Gi", "3"}, {"Ti", "4"}, {"Pi", "5"}, {"Ei", "6"}};
        String[][] decimal = {{"k", "1"}, {"K", "1"}, {"M", "2"}, {"G", "3"}, {"T", "4"}, {"P", "5"}, {"E", "6"}};
        boolean matched = false;
        for (String[] b : binary) {
            if (s.endsWith(b[0])) {
                mult = 1L << (10 * Integer.parseInt(b[1]));
                s = s.substring(0, s.length() - 2);
                matched = true;
                break;
            }
        }
        if (!matched) {
            for (String[] d : decimal) {
                if (s.endsWith(d[0]) && s.length() > 1 && Character.isDigit(s.charAt(s.length() - 2))) {
                    mult = (long) Math.pow(1000, Integer.parseInt(d[1]));
                    s = s.substring(0, s.length() - 1);
                    matched = true;
                    break;
                }
            }
        }
        if (!matched && s.endsWith("m")) {
            milli = true;
            s = s.substring(0, s.length() - 1);
        }
        try {
            BigDecimal v = new BigDecimal(s).multiply(BigDecimal.valueOf(mult));
            if (milli) {
                v = v.divide(BigDecimal.valueOf(1000));
            }
            return v.setScale(0, java.math.RoundingMode.CEILING).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    private static Map<String, Map<String, Long>> metricsByPod(JsonNode metrics) {
        Map<String, Map<String, Long>> out = new LinkedHashMap<>();
        for (JsonNode m : items(metrics)) {
            String pod = text(m.path("metadata").path("name"));
            Map<String, Long> containers = new LinkedHashMap<>();
            for (JsonNode c : m.path("containers")) {
                Long bytes = parseQuantity(text(c.path("usage").path("memory")));
                if (bytes != null) {
                    containers.put(text(c.path("name")), bytes);
                }
            }
            if (pod != null) {
                out.put(pod, containers);
            }
        }
        return out;
    }

    private static List<JsonNode> items(JsonNode list) {
        List<JsonNode> out = new ArrayList<>();
        if (list != null) {
            for (JsonNode n : list.path("items")) {
                out.add(n);
            }
        }
        return out;
    }

    private static String text(JsonNode n) {
        return n == null || n.isMissingNode() || n.isNull() ? null : n.asText();
    }

    private static Instant parseInstant(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(s);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Instant parseKst(Object s) {
        if (s == null) {
            return null;
        }
        try {
            return java.time.LocalDateTime.parse(String.valueOf(s), KST_FMT).atZone(ZoneId.of("Asia/Seoul")).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String kst(Instant i) {
        return i == null ? null : KST_FMT.format(i);
    }

    private static int intOf(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    /** "12-23 14:05" 꼴(경고 문장에 쓴다). */
    private static String shortKst(Instant i) {
        String s = kst(i);
        return s == null ? "" : s.substring(5, 16);
    }

    private static Map<String, Object> alert(String level, String message) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("level", level);
        a.put("message", message);
        return a;
    }

    // ------------------------------------------------------------------ 묶음 하나(Deployment · StatefulSet · 그 밖)

    private static final class Workload {
        String name;
        String kind;
        Map<String, String> selector = new LinkedHashMap<>();
        int replicas = 1;
        String desiredImage;
        int readyReplicas;
        int updatedReplicas;
        int availableReplicas;
        boolean generationObserved = true;
        String progressReason;
        boolean revisionMatch = true;
        final List<PodView> pods = new ArrayList<>();

        static Workload from(JsonNode n, String kind) {
            Workload w = new Workload();
            w.kind = kind;
            w.name = text(n.path("metadata").path("name"));
            Iterator<Map.Entry<String, JsonNode>> it = n.path("spec").path("selector").path("matchLabels").fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                w.selector.put(e.getKey(), e.getValue().asText());
            }
            JsonNode spec = n.path("spec");
            w.replicas = spec.has("replicas") ? spec.path("replicas").asInt(1) : 1;
            JsonNode containers = spec.path("template").path("spec").path("containers");
            if (containers.isArray() && containers.size() > 0) {
                w.desiredImage = text(containers.get(0).path("image"));
            }
            JsonNode st = n.path("status");
            w.readyReplicas = st.path("readyReplicas").asInt(0);
            w.updatedReplicas = st.path("updatedReplicas").asInt(0);
            w.availableReplicas = st.path("availableReplicas").asInt(0);
            long gen = n.path("metadata").path("generation").asLong(0);
            long observed = st.path("observedGeneration").asLong(gen);
            w.generationObserved = observed >= gen;
            for (JsonNode c : st.path("conditions")) {
                if ("Progressing".equals(text(c.path("type")))) {
                    w.progressReason = text(c.path("reason"));
                }
            }
            if ("StatefulSet".equals(kind)) {
                String cur = text(st.path("currentRevision"));
                String upd = text(st.path("updateRevision"));
                w.revisionMatch = cur == null || upd == null || cur.equals(upd);
            }
            return w;
        }

        static Workload loose(String name) {
            Workload w = new Workload();
            w.kind = "Pod";
            w.name = name;
            w.replicas = -1; // 정해 둔 대수가 없다
            return w;
        }

        boolean matches(Map<String, String> labels) {
            if (selector.isEmpty()) {
                return false;
            }
            for (Map.Entry<String, String> e : selector.entrySet()) {
                if (!e.getValue().equals(labels.get(e.getKey()))) {
                    return false;
                }
            }
            return true;
        }

        Map<String, Object> toItem(Instant now, List<Map<String, Object>> alerts) {
            String label = labelFor(name);
            String who = label != null ? label : name;
            List<PodView> live = new ArrayList<>();
            int evicted = 0;
            for (PodView p : pods) {
                if ("Failed".equals(p.phase)) {
                    if ("Evicted".equals(p.reason)) {
                        evicted++;
                    }
                    continue;
                }
                live.add(p);
            }
            String[] desired = splitImage(desiredImage);
            Set<String> runningTags = new LinkedHashSet<>();
            String repo = desired[0];
            for (PodView p : live) {
                String[] img = splitImage(p.image);
                if (img[1] != null) {
                    runningTags.add(img[1]);
                }
                if (repo == null) {
                    repo = img[0];
                }
            }
            String tag = desired[1] != null ? desired[1] : runningTags.stream().findFirst().orElse(null);

            int readyCount = 0;
            int restarts = 0;
            Instant started = null;
            Instant lastExitAt = null;
            String lastExitReason = null;
            Integer lastExitCode = null;
            String waiting = null;
            String waitingPod = null;
            Long used = null;
            Long limit = 0L;
            boolean limitKnown = !live.isEmpty();
            Long request = 0L;
            boolean requestKnown = !live.isEmpty();
            PodView pendingLong = null;
            for (PodView p : live) {
                if (p.ready) {
                    readyCount++;
                    if (p.startedAt != null && (started == null || p.startedAt.isAfter(started))) {
                        started = p.startedAt;
                    }
                }
                restarts += p.restarts;
                if (p.lastExitAt != null && (lastExitAt == null || p.lastExitAt.isAfter(lastExitAt))) {
                    lastExitAt = p.lastExitAt;
                    lastExitReason = p.lastExitReason;
                    lastExitCode = p.lastExitCode;
                }
                if (waiting == null && p.waitingReason != null && BAD_WAITING.contains(p.waitingReason)) {
                    waiting = p.waitingReason;
                    waitingPod = p.name;
                }
                if (p.memUsed != null) {
                    used = (used == null ? 0L : used) + p.memUsed;
                }
                if (p.memLimit == null) {
                    limitKnown = false;
                } else {
                    limit += p.memLimit;
                }
                if (p.memRequest == null) {
                    requestKnown = false;
                } else {
                    request += p.memRequest;
                }
                if ("Pending".equals(p.phase) && p.createdAt != null
                        && now.toEpochMilli() - p.createdAt.toEpochMilli() > PENDING_WARN_MS) {
                    pendingLong = p;
                }
            }

            String rollout;
            if ("Pod".equals(kind)) {
                rollout = "DONE";
            } else if (replicas == 0) {
                rollout = "OFF";
            } else if ("ProgressDeadlineExceeded".equals(progressReason)) {
                rollout = "STUCK";
            } else if (!generationObserved || !revisionMatch
                    || ("Deployment".equals(kind) && updatedReplicas < replicas)
                    || runningTags.size() > 1
                    || (tag != null && !runningTags.isEmpty() && !runningTags.contains(tag))) {
                rollout = "ROLLING";
            } else {
                rollout = "DONE";
            }

            boolean recent = lastExitAt != null && now.toEpochMilli() - lastExitAt.toEpochMilli() < RECENT_MS;
            boolean oomRecent = recent && "OOMKilled".equals(lastExitReason);
            Double pct = used != null && limitKnown && limit > 0 ? (double) used / limit : null;
            int want = replicas < 0 ? live.size() : replicas;

            List<String> notes = new ArrayList<>();
            String status = "OK";
            if ("OFF".equals(rollout)) {
                status = "OFF";
                notes.add("대수가 0 으로 꺼져 있습니다.");
            }
            if ("STUCK".equals(rollout)) {
                status = "DANGER";
                notes.add("배포가 멈췄습니다.");
                alerts.add(alert("danger", who + ": 새 판 " + tag + " 배포가 멈췄습니다(ProgressDeadlineExceeded). 새 서버가 정해진 시간 안에 뜨지 못했습니다."));
            } else if ("ROLLING".equals(rollout)) {
                status = "WARN";
                notes.add("새 판으로 바꾸는 중입니다.");
                alerts.add(alert("info", who + ": 새 판 " + tag + " 으로 바꾸는 중입니다(지금 " + String.join(", ", runningTags) + ")."));
            }
            if (waiting != null) {
                status = "DANGER";
                notes.add("서버가 뜨지 못하고 있습니다(" + waiting + ").");
                alerts.add(alert("danger", who + ": 서버가 뜨지 못하고 있습니다(" + waiting + ", " + waitingPod + ")."));
            }
            if (want > 0 && readyCount == 0 && !"OFF".equals(rollout)) {
                status = "DANGER";
                if (waiting == null) {
                    notes.add("준비된 서버가 없습니다.");
                    alerts.add(alert("danger", who + ": 준비된 서버가 하나도 없습니다."));
                }
            } else if (readyCount < want && !"ROLLING".equals(rollout) && !"STUCK".equals(rollout)) {
                status = worse(status, "WARN");
                notes.add("서버 " + want + "대 중 " + readyCount + "대만 준비됐습니다.");
                alerts.add(alert("warn", who + ": 서버 " + want + "대 중 " + readyCount + "대만 준비됐습니다."));
            }
            if (oomRecent) {
                status = "DANGER";
                notes.add("메모리 한도를 넘어 다시 시작됐습니다(OOMKilled).");
                alerts.add(alert("danger", who + ": " + shortKst(lastExitAt) + "에 메모리 한도를 넘어 강제로 다시 시작됐습니다(OOMKilled). 한도를 올리거나 힙을 줄여야 합니다."));
            } else if (recent) {
                status = worse(status, "WARN");
                String why = lastExitReason == null ? "이유 모름" : lastExitReason;
                notes.add("24시간 안에 다시 시작됐습니다(" + why + ").");
                alerts.add(alert("warn", who + ": " + shortKst(lastExitAt) + "에 다시 시작됐습니다(" + why
                        + (lastExitCode == null ? "" : ", 종료 코드 " + lastExitCode) + ")."));
            }
            if (pct != null && pct >= MEM_DANGER) {
                status = "DANGER";
                notes.add("메모리를 한도의 " + Math.round(pct * 100) + "% 쓰고 있습니다.");
                alerts.add(alert("danger", who + ": 메모리를 한도의 " + Math.round(pct * 100) + "% 쓰고 있습니다. 곧 OOMKilled 로 다시 시작될 수 있습니다."));
            } else if (pct != null && pct >= MEM_WARN) {
                status = worse(status, "WARN");
                notes.add("메모리를 한도의 " + Math.round(pct * 100) + "% 쓰고 있습니다.");
                alerts.add(alert("warn", who + ": 메모리를 한도의 " + Math.round(pct * 100) + "% 쓰고 있습니다."));
            }
            if (pendingLong != null) {
                status = worse(status, "WARN");
                long min = (now.toEpochMilli() - pendingLong.createdAt.toEpochMilli()) / 60000;
                notes.add("자리를 못 잡은 서버가 있습니다(Pending).");
                alerts.add(alert("warn", who + ": " + pendingLong.name + " 이 " + min + "분째 자리를 못 잡고 있습니다(Pending). 노드 메모리가 모자랄 수 있습니다."));
            }
            if (evicted > 0) {
                status = worse(status, "WARN");
                notes.add("노드가 쫓아낸 서버 " + evicted + "개가 남아 있습니다(Evicted).");
                alerts.add(alert("warn", who + ": 노드 자원이 모자라 쫓겨난 서버 " + evicted + "개가 남아 있습니다(Evicted)."));
            }

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("label", label);
            item.put("kind", kind);
            item.put("status", status);
            item.put("image", repo);
            item.put("tag", tag);
            item.put("running_tags", new ArrayList<>(runningTags));
            item.put("rollout", rollout);
            item.put("replicas", replicas < 0 ? null : replicas);
            item.put("pod_count", live.size());
            item.put("ready_count", readyCount);
            item.put("started_at", kst(started));
            item.put("uptime_sec", started == null ? null : Math.max(0, (now.toEpochMilli() - started.toEpochMilli()) / 1000));
            item.put("restarts", restarts);
            item.put("restarted_recently", recent);
            item.put("oom_recently", oomRecent);
            item.put("last_exit_reason", lastExitReason);
            item.put("last_exit_code", lastExitCode);
            item.put("last_exit_at", kst(lastExitAt));
            item.put("waiting_reason", waiting);
            item.put("evicted_count", evicted);
            item.put("memory_used_bytes", used);
            item.put("memory_limit_bytes", limitKnown && limit > 0 ? limit : null);
            item.put("memory_request_bytes", requestKnown && request > 0 ? request : null);
            item.put("memory_pct", pct == null ? null : Math.round(pct * 1000) / 10.0);
            item.put("notes", notes);
            List<Map<String, Object>> podRows = new ArrayList<>();
            for (PodView p : live) {
                podRows.add(p.toRow(now));
            }
            item.put("pods", podRows);
            return item;
        }

        private static String worse(String a, String b) {
            return severity(a) <= severity(b) ? a : b;
        }
    }

    private static final class PodView {
        String name;
        String phase;
        String reason;
        String node;
        Map<String, String> labels = new LinkedHashMap<>();
        Instant createdAt;
        Instant startedAt;
        boolean ready;
        int restarts;
        String waitingReason;
        String lastExitReason;
        Integer lastExitCode;
        Instant lastExitAt;
        String image;
        Long memLimit;
        Long memRequest;
        Long memUsed;

        static PodView from(JsonNode n, Map<String, Map<String, Long>> usage) {
            PodView p = new PodView();
            JsonNode meta = n.path("metadata");
            p.name = text(meta.path("name"));
            Iterator<Map.Entry<String, JsonNode>> it = meta.path("labels").fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                p.labels.put(e.getKey(), e.getValue().asText());
            }
            p.createdAt = parseInstant(text(meta.path("creationTimestamp")));
            p.phase = text(n.path("status").path("phase"));
            p.reason = text(n.path("status").path("reason"));
            p.node = text(n.path("spec").path("nodeName"));

            // 앞의 컨테이너를 그 파드의 주인공으로 본다(이 클러스터의 차트는 모두 컨테이너 하나다).
            JsonNode containers = n.path("spec").path("containers");
            String mainName = null;
            if (containers.isArray() && containers.size() > 0) {
                JsonNode c = containers.get(0);
                mainName = text(c.path("name"));
                p.image = text(c.path("image"));
                p.memLimit = parseQuantity(text(c.path("resources").path("limits").path("memory")));
                p.memRequest = parseQuantity(text(c.path("resources").path("requests").path("memory")));
            }
            JsonNode statuses = n.path("status").path("containerStatuses");
            boolean allReady = statuses.isArray() && statuses.size() > 0;
            for (JsonNode cs : statuses) {
                if (!cs.path("ready").asBoolean(false)) {
                    allReady = false;
                }
                p.restarts += cs.path("restartCount").asInt(0);
                String csName = text(cs.path("name"));
                boolean main = mainName == null || mainName.equals(csName);
                if (!main) {
                    continue;
                }
                JsonNode state = cs.path("state");
                p.startedAt = parseInstant(text(state.path("running").path("startedAt")));
                p.waitingReason = text(state.path("waiting").path("reason"));
                JsonNode term = cs.path("lastState").path("terminated");
                if (term.isMissingNode() || term.isNull()) {
                    term = state.path("terminated");
                }
                if (!term.isMissingNode() && !term.isNull()) {
                    p.lastExitReason = text(term.path("reason"));
                    p.lastExitCode = term.has("exitCode") ? term.path("exitCode").asInt() : null;
                    p.lastExitAt = parseInstant(text(term.path("finishedAt")));
                }
            }
            p.ready = allReady && "Running".equals(p.phase);
            Map<String, Long> u = usage.get(p.name);
            if (u != null) {
                p.memUsed = mainName != null && u.containsKey(mainName)
                        ? u.get(mainName)
                        : u.values().stream().mapToLong(Long::longValue).sum();
            }
            return p;
        }

        Map<String, Object> toRow(Instant now) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("phase", phase);
            row.put("ready", ready);
            row.put("node", node);
            row.put("tag", splitImage(image)[1]);
            row.put("started_at", kst(startedAt));
            row.put("uptime_sec", startedAt == null ? null : Math.max(0, (now.toEpochMilli() - startedAt.toEpochMilli()) / 1000));
            row.put("restarts", restarts);
            row.put("waiting_reason", waitingReason);
            row.put("last_exit_reason", lastExitReason);
            row.put("last_exit_code", lastExitCode);
            row.put("last_exit_at", kst(lastExitAt));
            row.put("memory_used_bytes", memUsed);
            row.put("memory_limit_bytes", memLimit);
            return row;
        }
    }

    // ------------------------------------------------------------------ 클러스터 밖: Eureka 등록 시각

    private Map<String, Object> fallback(Instant now, String reason, String message) {
        List<Map<String, Object>> items = new ArrayList<>();
        Instant latest = null;
        String latestName = null;
        int pods = 0;
        DiscoveryClient client = discoveryClientProvider.getIfAvailable();
        if (client != null) {
            try {
                for (String service : client.getServices()) {
                    List<ServiceInstance> instances = client.getInstances(service);
                    if (instances == null || instances.isEmpty()) {
                        continue;
                    }
                    Instant started = null;
                    List<Map<String, Object>> rows = new ArrayList<>();
                    for (ServiceInstance inst : instances) {
                        Instant up = eurekaUpTime(inst);
                        if (up != null && (started == null || up.isAfter(started))) {
                            started = up;
                        }
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("name", inst.getInstanceId());
                        row.put("phase", "Running");
                        row.put("ready", true);
                        row.put("started_at", kst(up));
                        row.put("uptime_sec", up == null ? null : Math.max(0, (now.toEpochMilli() - up.toEpochMilli()) / 1000));
                        rows.add(row);
                    }
                    String name = service.toLowerCase(Locale.ROOT);
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", name);
                    item.put("label", labelFor(name));
                    item.put("kind", "Eureka");
                    item.put("status", "OK");
                    item.put("pod_count", rows.size());
                    item.put("ready_count", rows.size());
                    item.put("started_at", kst(started));
                    item.put("uptime_sec", started == null ? null : Math.max(0, (now.toEpochMilli() - started.toEpochMilli()) / 1000));
                    item.put("notes", List.of());
                    item.put("pods", rows);
                    items.add(item);
                    pods += rows.size();
                    if (started != null && (latest == null || started.isAfter(latest))) {
                        latest = started;
                        latestName = item.get("label") != null ? String.valueOf(item.get("label")) : name;
                    }
                }
            } catch (RuntimeException e) {
                log.debug("Eureka 목록을 읽지 못했습니다: {}", e.getClass().getSimpleName());
            }
        }
        items.sort(Comparator.comparing(m -> String.valueOf(m.get("name"))));

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("workloads", items.size());
        summary.put("ok", items.size());
        summary.put("warn", 0);
        summary.put("danger", 0);
        summary.put("pods", pods);
        summary.put("ready_pods", pods);
        summary.put("latest_start_at", kst(latest));
        summary.put("latest_start_name", latestName);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked_at", KST_FMT.format(now));
        result.put("source", "eureka");
        result.put("ready", false);
        result.put("reason", reason);
        result.put("message", message);
        result.put("namespace", kube.namespace());
        result.put("metrics_ready", false);
        result.put("failed_parts", List.of());
        result.put("summary", summary);
        result.put("alerts", List.of());
        result.put("items", items);
        return result;
    }

    private static Instant eurekaUpTime(ServiceInstance inst) {
        if (inst instanceof EurekaServiceInstance e && e.getInstanceInfo() != null && e.getInstanceInfo().getLeaseInfo() != null) {
            long up = e.getInstanceInfo().getLeaseInfo().getServiceUpTimestamp();
            long reg = e.getInstanceInfo().getLeaseInfo().getRegistrationTimestamp();
            long t = up > 0 ? up : reg;
            return t > 0 ? Instant.ofEpochMilli(t) : null;
        }
        return null;
    }
}
