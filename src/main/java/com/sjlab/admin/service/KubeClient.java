package com.sjlab.admin.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 쿠버네티스 API 를 클러스터 안에서 읽는 작은 클라이언트(2026-12-23, 관리자 후보 4번).
 *
 * <p>파드에 붙는 서비스 계정 출입증(`/var/run/secrets/kubernetes.io/serviceaccount/token`)과 그 CA 로 API 서버에
 * GET 만 한다. 권한은 sj-lab-admin 차트의 Role 이 정한다(파드 · Deployment · StatefulSet · 파드 메모리 사용량 읽기).
 * 클러스터 밖(로컬)에서는 그 파일이 없으니 {@link #inCluster()} 가 false 이고 아무것도 묻지 않는다.
 *
 * <p>출입증은 쿠버네티스가 한 시간 안팎마다 파일을 바꿔 쓰므로 부를 때마다 다시 읽는다.
 */
@Component
public class KubeClient {

    private static final Logger log = LoggerFactory.getLogger(KubeClient.class);
    private static final Path SA_DIR = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");
    private static final Duration TIMEOUT = Duration.ofSeconds(6);

    private final String baseUrl;
    private final HttpClient client;
    private final String namespace;
    private final ObjectMapper mapper;

    public KubeClient(@Value("${admin.deploys.namespace:}") String configuredNamespace, ObjectMapper mapper) {
        this.mapper = mapper;
        String host = System.getenv("KUBERNETES_SERVICE_HOST");
        String port = System.getenv("KUBERNETES_SERVICE_PORT");
        Path ca = SA_DIR.resolve("ca.crt");
        String url = null;
        HttpClient http = null;
        if (host != null && !host.isBlank() && Files.isReadable(ca) && Files.isReadable(SA_DIR.resolve("token"))) {
            try {
                http = HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(TIMEOUT)
                        .sslContext(sslContextFor(ca))
                        .build();
                String h = host.contains(":") ? "[" + host + "]" : host;
                url = "https://" + h + ":" + (port == null || port.isBlank() ? "443" : port.trim());
            } catch (Exception e) {
                log.warn("쿠버네티스 CA 를 읽지 못해 배포 정보를 끕니다: {}", e.getClass().getSimpleName());
                http = null;
                url = null;
            }
        }
        this.baseUrl = url;
        this.client = http;
        this.namespace = resolveNamespace(configuredNamespace);
    }

    /** 클러스터 안에서 돌고 있고 출입증 · CA 가 있으면 true. */
    public boolean inCluster() {
        return baseUrl != null && client != null;
    }

    public String namespace() {
        return namespace;
    }

    /**
     * API 경로 하나를 GET 해 JSON 으로 돌려준다(예: {@code /api/v1/namespaces/sj-lab/pods}).
     *
     * @throws KubeApiException 2xx 가 아니거나 연결이 실패하면. 상태 코드를 담는다(연결 실패는 0).
     */
    public JsonNode get(String path) throws KubeApiException {
        if (!inCluster()) {
            throw new KubeApiException(0, "NOT_IN_CLUSTER");
        }
        try {
            String token = Files.readString(SA_DIR.resolve("token"), StandardCharsets.UTF_8).trim();
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(TIMEOUT)
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<InputStream> res = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = res.body()) {
                if (res.statusCode() / 100 != 2) {
                    throw new KubeApiException(res.statusCode(), "HTTP " + res.statusCode());
                }
                return mapper.readTree(body);
            }
        } catch (KubeApiException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new KubeApiException(0, "INTERRUPTED");
        } catch (IOException e) {
            throw new KubeApiException(0, e.getClass().getSimpleName());
        }
    }

    private static String resolveNamespace(String configured) {
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        try {
            Path file = SA_DIR.resolve("namespace");
            if (Files.isReadable(file)) {
                String ns = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (!ns.isEmpty()) {
                    return ns;
                }
            }
        } catch (IOException ignored) {
            // 아래 기본값으로 간다.
        }
        return "sj-lab";
    }

    private static SSLContext sslContextFor(Path caFile) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        try (InputStream in = Files.newInputStream(caFile)) {
            Collection<? extends Certificate> certs = cf.generateCertificates(in);
            int i = 0;
            for (Certificate c : certs) {
                ks.setCertificateEntry("kube-ca-" + (i++), c);
            }
        }
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, tmf.getTrustManagers(), null);
        return ctx;
    }

    /** 쿠버네티스 API 실패. {@link #status()} 가 0 이면 연결 자체가 안 된 것이다. */
    public static final class KubeApiException extends Exception {
        private final int status;

        public KubeApiException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
