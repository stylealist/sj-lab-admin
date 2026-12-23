package com.sjlab.admin.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DeployStatusServiceTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-12-23T06:00:00Z");

    private static JsonNode json(String s) throws Exception {
        return M.readTree(s.replace('\'', '"'));
    }

    private static String deployment(String name, int replicas, String image, int updated, int available, String progress) {
        return "{'metadata':{'name':'" + name + "','generation':3},"
                + "'spec':{'replicas':" + replicas + ",'selector':{'matchLabels':{'app':'" + name + "'}},"
                + "'template':{'spec':{'containers':[{'name':'" + name + "','image':'" + image + "'}]}}},"
                + "'status':{'observedGeneration':3,'replicas':" + replicas + ",'readyReplicas':" + available
                + ",'updatedReplicas':" + updated + ",'availableReplicas':" + available
                + ",'conditions':[{'type':'Progressing','reason':'" + progress + "'}]}}";
    }

    private static String pod(String name, String app, String image, String phase, boolean ready, String startedAt,
            int restarts, String lastTerminated, String waiting, String limit) {
        String state = waiting != null
                ? "{'waiting':{'reason':'" + waiting + "'}}"
                : "{'running':{'startedAt':'" + startedAt + "'}}";
        return "{'metadata':{'name':'" + name + "','labels':{'app':'" + app + "'},'creationTimestamp':'2026-12-23T05:00:00Z'},"
                + "'spec':{'nodeName':'master-1','containers':[{'name':'" + app + "','image':'" + image + "',"
                + "'env':[{'name':'DB_PASSWORD','value':'secret-value'}],"
                + "'resources':{'limits':{'memory':'" + limit + "'},'requests':{'memory':'320Mi'}}}]},"
                + "'status':{'phase':'" + phase + "','containerStatuses':[{'name':'" + app + "','ready':" + ready
                + ",'restartCount':" + restarts + ",'state':" + state
                + (lastTerminated == null ? "" : ",'lastState':{'terminated':" + lastTerminated + "}") + "}]}}";
    }

    @Test
    void parsesQuantities() {
        assertEquals(512L * 1024 * 1024, DeployStatusService.parseQuantity("512Mi"));
        assertEquals(1152L * 1024 * 1024, DeployStatusService.parseQuantity("1152Mi"));
        assertEquals(245332L * 1024, DeployStatusService.parseQuantity("245332Ki"));
        assertEquals(1_000_000_000L, DeployStatusService.parseQuantity("1G"));
        assertEquals(129_000_000L, DeployStatusService.parseQuantity("129e6"));
        assertEquals(1L, DeployStatusService.parseQuantity("500m"));
        assertNull(DeployStatusService.parseQuantity(""));
        assertNull(DeployStatusService.parseQuantity("abc"));
    }

    @Test
    void splitsImageWithoutRegistryHost() {
        String[] a = DeployStatusService.splitImage("sj-lab-registry.kr.ncr.ntruss.com/sj-lab-admin:9");
        assertEquals("sj-lab-admin", a[0]);
        assertEquals("9", a[1]);
        String[] b = DeployStatusService.splitImage("localhost:5000/team/app");
        assertEquals("app", b[0]);
        assertEquals("latest", b[1]);
        String[] c = DeployStatusService.splitImage("postgres@sha256:0123456789abcdef0123");
        assertEquals("postgres", c[0]);
        assertEquals("@0123456789ab", c[1]);
    }

    @Test
    void labelsKnownServices() {
        assertEquals("관리자 서버", DeployStatusService.labelFor("sj-lab-admin"));
        assertEquals("API 게이트웨이", DeployStatusService.labelFor("APIGATEWAY-SERVICE"));
        assertEquals("sjlab DB", DeployStatusService.labelFor("postgresql-sjlab"));
        assertEquals("QFieldCloud DB", DeployStatusService.labelFor("postgres-qfield"));
        assertNull(DeployStatusService.labelFor("something-else"));
    }

    @Test
    void healthyDeploymentWithMetrics() throws Exception {
        JsonNode deploys = json("{'items':[" + deployment("sj-lab-admin", 1, "reg.example/sj-lab-admin:9", 1, 1, "NewReplicaSetAvailable") + "]}");
        JsonNode pods = json("{'items':[" + pod("sj-lab-admin-abc12345-x1y2z", "sj-lab-admin", "reg.example/sj-lab-admin:9",
                "Running", true, "2026-12-23T04:00:00Z", 0, null, null, "576Mi") + "]}");
        JsonNode metrics = json("{'items':[{'metadata':{'name':'sj-lab-admin-abc12345-x1y2z'},'containers':[{'name':'sj-lab-admin','usage':{'memory':'300Mi'}}]}]}");

        Map<String, Object> out = DeployStatusService.summarize(pods, deploys, null, metrics, NOW);
        List<Map<String, Object>> items = rows(out.get("items"));
        assertEquals(1, items.size());
        Map<String, Object> it = items.get(0);
        assertEquals("OK", it.get("status"));
        assertEquals("DONE", it.get("rollout"));
        assertEquals("9", it.get("tag"));
        assertEquals("sj-lab-admin", it.get("image"));
        assertEquals("2026-12-23 13:00:00", it.get("started_at"));
        assertEquals(7200L, it.get("uptime_sec"));
        assertEquals(300L * 1024 * 1024, it.get("memory_used_bytes"));
        assertEquals(576L * 1024 * 1024, it.get("memory_limit_bytes"));
        assertTrue(rows(out.get("alerts")).isEmpty());
        // 응답 어디에도 환경변수 값 · 레지스트리 주소가 실리지 않는다
        String whole = out.toString();
        assertFalse(whole.contains("secret-value"));
        assertFalse(whole.contains("reg.example"));
    }

    @Test
    void oomKilledRecentlyIsDanger() throws Exception {
        String term = "{'reason':'OOMKilled','exitCode':137,'finishedAt':'2026-12-23T05:30:00Z'}";
        JsonNode deploys = json("{'items':[" + deployment("sj-lab-estate", 1, "r/sj-lab-estate:40", 1, 1, "NewReplicaSetAvailable") + "]}");
        JsonNode pods = json("{'items':[" + pod("sj-lab-estate-abc12345-aaaaa", "sj-lab-estate", "r/sj-lab-estate:40",
                "Running", true, "2026-12-23T05:30:05Z", 3, term, null, "1152Mi") + "]}");

        Map<String, Object> out = DeployStatusService.summarize(pods, deploys, null, null, NOW);
        Map<String, Object> it = rows(out.get("items")).get(0);
        assertEquals("DANGER", it.get("status"));
        assertEquals(Boolean.TRUE, it.get("oom_recently"));
        assertEquals("OOMKilled", it.get("last_exit_reason"));
        assertEquals(137, it.get("last_exit_code"));
        assertEquals(3, it.get("restarts"));
        assertNull(it.get("memory_used_bytes")); // metrics-server 없음
        Map<String, Object> summary = cast(out.get("summary"));
        assertEquals(1, summary.get("oom_recently"));
        assertEquals("danger", rows(out.get("alerts")).get(0).get("level"));
    }

    @Test
    void rollingAndStuckDeployments() throws Exception {
        JsonNode deploys = json("{'items':["
                + deployment("sj-lab-admin", 1, "r/sj-lab-admin:10", 0, 1, "ReplicaSetUpdated") + ","
                + deployment("sj-lab-openapi", 1, "r/sj-lab-openapi:7", 0, 1, "ProgressDeadlineExceeded") + "]}");
        JsonNode pods = json("{'items':["
                + pod("sj-lab-admin-old11111-aaaaa", "sj-lab-admin", "r/sj-lab-admin:9", "Running", true, "2026-12-23T01:00:00Z", 0, null, null, "576Mi") + ","
                + pod("sj-lab-admin-new22222-bbbbb", "sj-lab-admin", "r/sj-lab-admin:10", "Running", false, "2026-12-23T05:59:00Z", 0, null, null, "576Mi") + ","
                + pod("sj-lab-openapi-new3333-ccccc", "sj-lab-openapi", "r/sj-lab-openapi:7", "Pending", false, null, 0, null, "ImagePullBackOff", "576Mi") + ","
                + pod("sj-lab-openapi-old4444-ddddd", "sj-lab-openapi", "r/sj-lab-openapi:6", "Running", true, "2026-12-22T01:00:00Z", 0, null, null, "576Mi") + "]}");

        Map<String, Object> out = DeployStatusService.summarize(pods, deploys, null, null, NOW);
        List<Map<String, Object>> items = rows(out.get("items"));
        Map<String, Object> openapi = items.get(0); // DANGER 가 먼저
        Map<String, Object> admin = items.get(1);
        assertEquals("sj-lab-openapi", openapi.get("name"));
        assertEquals("STUCK", openapi.get("rollout"));
        assertEquals("DANGER", openapi.get("status"));
        assertEquals("ImagePullBackOff", openapi.get("waiting_reason"));
        assertEquals("ROLLING", admin.get("rollout"));
        assertEquals("WARN", admin.get("status"));
        assertEquals("10", admin.get("tag"));
        assertEquals(List.of("9", "10"), admin.get("running_tags"));
        Map<String, Object> summary = cast(out.get("summary"));
        assertEquals(1, summary.get("rolling"));
        assertEquals(1, summary.get("stuck"));
    }

    @Test
    void memoryNearLimitAndLoosePodsAndEvicted() throws Exception {
        JsonNode pods = json("{'items':["
                + pod("jenkins-0", "jenkins", "jenkins/jenkins:lts", "Running", true, "2026-12-20T00:00:00Z", 0, null, null, "") + ","
                + "{'metadata':{'name':'sj-lab-scheduler-aaaaaaaa-zzzzz','labels':{'app':'sj-lab-scheduler'}},'status':{'phase':'Failed','reason':'Evicted'},'spec':{'containers':[{'name':'x','image':'r/sj-lab-scheduler:5'}]}},"
                + pod("sj-lab-scheduler-bbbbbbbb-yyyyy", "sj-lab-scheduler", "r/sj-lab-scheduler:5", "Running", true, "2026-12-23T05:00:00Z", 0, null, null, "896Mi") + ","
                + "{'metadata':{'name':'job-done-xxxxx','labels':{'job-name':'job-done'}},'status':{'phase':'Succeeded'},'spec':{'containers':[]}}"
                + "]}");
        JsonNode metrics = json("{'items':[{'metadata':{'name':'sj-lab-scheduler-bbbbbbbb-yyyyy'},'containers':[{'name':'sj-lab-scheduler','usage':{'memory':'870Mi'}}]}]}");

        Map<String, Object> out = DeployStatusService.summarize(pods, null, null, metrics, NOW);
        List<Map<String, Object>> items = rows(out.get("items"));
        assertEquals(2, items.size()); // 끝난 작업(Succeeded)은 뺀다
        Map<String, Object> scheduler = items.stream().filter(i -> "sj-lab-scheduler".equals(i.get("name"))).findFirst().orElseThrow();
        assertEquals("DANGER", scheduler.get("status")); // 870/896 = 97%
        assertEquals(1, scheduler.get("evicted_count"));
        assertEquals(1, scheduler.get("pod_count"));
        Map<String, Object> jenkins = items.stream().filter(i -> "jenkins".equals(i.get("name"))).findFirst().orElseThrow();
        assertNull(jenkins.get("memory_limit_bytes"));
        Map<String, Object> summary = cast(out.get("summary"));
        assertEquals(List.of("Jenkins"), summary.get("no_limit"));
        assertEquals(870L * 1024 * 1024, summary.get("memory_used_limited_bytes"));
        assertEquals(1, summary.get("evicted"));
    }

    @Test
    void tourMaskHidesNodesAndEurekaIdsWithoutTouchingSource() throws Exception {
        JsonNode pods = json("{'items':[" + pod("sj-lab-admin-abc12345-x1y2z", "sj-lab-admin", "r/sj-lab-admin:9",
                "Running", true, "2026-12-23T04:00:00Z", 0, null, null, "576Mi") + "]}");
        Map<String, Object> out = DeployStatusService.summarize(pods, null, null, null, NOW);
        Map<String, Object> masked = TourMasker.deploys(out);
        Map<String, Object> maskedPod = rows(rows(masked.get("items")).get(0).get("pods")).get(0);
        assertEquals("노드 1", maskedPod.get("node"));
        assertEquals(Boolean.TRUE, masked.get("masked"));
        Map<String, Object> originalPod = rows(rows(out.get("items")).get(0).get("pods")).get(0);
        assertEquals("master-1", originalPod.get("node"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object o) {
        return (List<Map<String, Object>>) o;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }
}
