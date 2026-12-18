package com.sjlab.admin.controller;

import com.sjlab.admin.auth.AdminAccessGuard;
import com.sjlab.admin.auth.AuthClient;
import com.sjlab.admin.auth.AuthUser;
import com.sjlab.admin.service.AdminService;
import com.sjlab.admin.service.TourMasker;
import com.sjlab.admin.service.VisitRecorder;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 관리자 페이지 API 컨트롤러 (context-path {@code /admin}).
 *
 * <p>{@code /status} 는 배포 확인용으로 인증 없이 응답하고, {@code /me} 는 로그인한 사용자의
 * 관리자 여부를 알린다. 데이터 엔드포인트는 로그인한 누구나 볼 수 있지만(포트폴리오 둘러보기),
 * QFieldCloud 조직 admin 이 아니면 개인정보·내부 정보를 가린 응답을 받고({@link TourMasker})
 * 새로 고침(refresh=true)도 무시된다 — 서비스 점검·수집 현황 계산을 다시 돌리지 않는다.
 */
@RestController
public class AdminController {

    /** 관리자 판정 기준을 화면에 알리는 값 — 화면이 안내 문구를 고른다. */
    public static final String ADMIN_SOURCE = "qfieldcloud_organization_admin";

    /** /admin/me 의 view_mode — admin 이면 전부, tour 면 가린 응답. */
    public static final String VIEW_ADMIN = "admin";
    public static final String VIEW_TOUR = "tour";

    private final AdminService adminService;
    private final AuthClient authClient;
    private final AdminAccessGuard adminAccessGuard;
    private final VisitRecorder visitRecorder;

    public AdminController(
            AdminService adminService,
            AuthClient authClient,
            AdminAccessGuard adminAccessGuard,
            VisitRecorder visitRecorder) {
        this.adminService = adminService;
        this.authClient = authClient;
        this.adminAccessGuard = adminAccessGuard;
        this.visitRecorder = visitRecorder;
    }

    /**
     * 사이트를 열 때 화면이 한 번 보내는 접속 기록(2026-12-18).
     *
     * <p>본문: {@code {"site": "hub|map|estate|openapi|admin|login", "path": "/estate/", "mobile": false}}.
     * 로그인 화면(login)만 출입증 없이 받고, 나머지는 출입증이 맞을 때만 센다.
     * <b>결과와 상관없이 늘 204</b>다 — 기록은 부가 기능이라 화면이 오류를 볼 일이 없어야 한다.
     */
    @PostMapping("/visits")
    public ResponseEntity<Void> recordVisit(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest request) {
        if (body != null) {
            String site = body.get("site") instanceof String s ? s : null;
            String path = body.get("path") instanceof String p ? p : null;
            boolean mobile = Boolean.TRUE.equals(body.get("mobile"));
            String username = null;
            if (site != null && !VisitRecorder.LOGIN_SITE.equals(site)
                    && authorization != null && !authorization.isBlank()) {
                try {
                    username = authClient.requireUser(authorization).username();
                } catch (RuntimeException e) {
                    username = null; // 출입증이 틀리면 세지 않는다
                }
            }
            visitRecorder.record(site, path, mobile, username, clientIp(request));
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * 사이트 접속 현황. 아이디 · IP 칸이 있으면 사람별 · 최근 접속 목록도 담는다. 지금 보고 있는
     * 사람의 IP 와 같은 줄에는 {@code mine:true} 를 붙인다(내 접속과 외부 접속을 가르려고).
     * 둘러보기 응답은 아이디를 가명으로, IP 를 앞 두 마디만 남겨 보낸다.
     */
    @GetMapping("/visits")
    public Map<String, Object> visits(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "days", defaultValue = "14") int days,
            HttpServletRequest request) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = new LinkedHashMap<>(adminService.getVisits(days));
        String viewerIp = VisitRecorder.cleanIpForCompare(clientIp(request));
        if (Boolean.TRUE.equals(data.get("identity_ready"))) {
            data.put("viewer_ip", viewerIp);
            data.put("people", markMine(data.get("people"), viewerIp));
            data.put("recent", markMine(data.get("recent"), viewerIp));
        }
        return admin ? data : TourMasker.visits(data);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> markMine(Object rows, String viewerIp) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) m);
                    Object ip = copy.get("client_ip");
                    copy.put("mine", viewerIp != null && ip != null && viewerIp.equals(String.valueOf(ip)));
                    out.add(copy);
                }
            }
        }
        return out;
    }

    /** 접속한 곳의 IP. 게이트웨이 · ingress 가 붙인 X-Forwarded-For 의 첫 값. */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return adminService.getStatus();
    }

    @GetMapping("/me")
    public Map<String, Object> me(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        AuthUser user = authClient.requireUser(authorization);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("username", user.username());
        boolean admin = adminAccessGuard.isAdmin(user);
        result.put("is_admin", admin);
        result.put("view_mode", admin ? VIEW_ADMIN : VIEW_TOUR);
        result.put("admin_source", ADMIN_SOURCE);
        return result;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = adminService.getOverview(refresh && admin);
        return admin ? data : TourMasker.markOnly(data);
    }

    @GetMapping("/services")
    public Map<String, Object> services(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = adminService.getServiceStatuses(refresh && admin);
        return admin ? data : TourMasker.services(data);
    }

    @GetMapping("/members")
    public Map<String, Object> members(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = adminService.getMembersSummary();
        return admin ? data : TourMasker.members(data);
    }

    @GetMapping("/openapi")
    public Map<String, Object> openapi(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "days", defaultValue = "14") int days) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = adminService.getOpenApiUsage(days);
        return admin ? data : TourMasker.openApi(data);
    }

    @GetMapping("/batches")
    public Map<String, Object> batches(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = adminService.getBatchStatuses(refresh && admin);
        return admin ? data : TourMasker.markOnly(data);
    }

    /** 로그인은 반드시 확인한다(없으면 401). 관리자인지만 돌려준다 — 아니면 둘러보기 응답이다. */
    private boolean isAdmin(String authorization) {
        AuthUser user = authClient.requireUser(authorization);
        return adminAccessGuard.isAdmin(user);
    }

    public static class UnauthorizedException extends RuntimeException {
        public final String code;

        public UnauthorizedException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    public static class ForbiddenException extends RuntimeException {
        public final String code;

        public ForbiddenException(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    public static class NotReadyException extends RuntimeException {
        public final String code;

        public NotReadyException(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
