package com.sjlab.admin.auth;

import com.sjlab.admin.controller.AdminController;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * Authorization 헤더의 JWT 토큰이 누구 것인지 {@code sj-lab-authserver} ({@code GET /auth/me})에 묻는다.
 *
 * <p>sj-lab-estate 의 AuthClient 와 같은 계약·60초 캐시를 사용한다. 토큰 원문은 로그에 남기지 않는다.
 */
@Component
public class AuthClient {

    private static final Logger log = LoggerFactory.getLogger(AuthClient.class);
    private static final long CACHE_TTL_MS = 60_000L;
    private static final int CACHE_MAX = 500;

    private final RestTemplate restTemplate;
    private final String authBaseUrl;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public AuthClient(
            @Qualifier("loadBalancedRestTemplate") RestTemplate loadBalanced,
            @Qualifier("directRestTemplate") RestTemplate direct,
            @Value("${admin.auth.base-url:http://SJ-LAB-AUTHSERVER}") String authBaseUrl) {
        this.authBaseUrl = authBaseUrl;
        String host = authBaseUrl.replaceFirst("^https?://", "").split("/")[0];
        boolean serviceName = !host.matches(".*[.:].*") && !host.contains("localhost");
        this.restTemplate = serviceName ? loadBalanced : direct;
    }

    /** 토큰을 검증해 로그인 계정과 QFieldCloud 조직 admin 여부를 돌려준다. 없거나 만료되면 401. */
    public AuthUser requireUser(String authorizationHeader) {
        if (!StringUtils.hasText(authorizationHeader)) {
            throw new AdminController.UnauthorizedException(
                    "LOGIN_REQUIRED", "로그인이 필요합니다.");
        }

        Cached cached = cache.get(authorizationHeader);
        if (cached != null && System.currentTimeMillis() - cached.at < CACHE_TTL_MS) {
            return cached.user;
        }

        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, authorizationHeader);
        try {
            @SuppressWarnings("rawtypes")
            Map body = restTemplate
                    .exchange(authBaseUrl + "/auth/me", HttpMethod.GET, new HttpEntity<>(headers), Map.class)
                    .getBody();
            Object username = body == null ? null : body.get("username");
            if (username == null || !StringUtils.hasText(username.toString())) {
                throw new AdminController.UnauthorizedException(
                        "LOGIN_REQUIRED", "로그인 정보를 확인하지 못했습니다.");
            }
            // 로그인 서버가 옛 판(이 값이 없을 때)이면 관리자 아님으로 읽는다 — 문을 여는 쪽으로 넘겨짚지 않는다.
            boolean organizationAdmin = Boolean.TRUE.equals(body.get("qfc_org_admin"));
            AuthUser user = new AuthUser(username.toString(), organizationAdmin);
            if (cache.size() >= CACHE_MAX) {
                cache.clear();
            }
            cache.put(authorizationHeader, new Cached(user));
            return user;
        } catch (HttpStatusCodeException e) {
            cache.remove(authorizationHeader);
            throw new AdminController.UnauthorizedException(
                    "LOGIN_REQUIRED", "로그인이 만료됐거나 올바르지 않습니다. 다시 로그인해 주세요.");
        } catch (RestClientException e) {
            log.warn("로그인 서버 호출 실패: {}", e.getClass().getSimpleName());
            throw new AdminController.NotReadyException(
                    "AUTH_UNAVAILABLE", "로그인 서버에 연결하지 못했습니다. 잠시 후 다시 시도해 주세요.");
        }
    }

    private static final class Cached {
        private final AuthUser user;
        private final long at = System.currentTimeMillis();

        private Cached(AuthUser user) {
            this.user = user;
        }
    }
}
