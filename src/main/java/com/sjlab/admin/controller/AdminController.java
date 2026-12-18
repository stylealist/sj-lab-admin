package com.sjlab.admin.controller;

import com.sjlab.admin.auth.AdminAccessGuard;
import com.sjlab.admin.auth.AuthClient;
import com.sjlab.admin.auth.AuthUser;
import com.sjlab.admin.service.AdminService;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 관리자 페이지 API 컨트롤러 (context-path {@code /admin}).
 *
 * <p>{@code /status} 는 배포 확인용으로 인증 없이 응답하고, {@code /me} 는 로그인한 사용자의
 * 관리자 여부를 알리며, 나머지 모든 데이터 엔드포인트는 QFieldCloud 조직에서 admin 역할인 계정만
 * 접근할 수 있다({@link AdminAccessGuard}).
 */
@RestController
public class AdminController {

    /** 관리자 판정 기준을 화면에 알리는 값 — 화면이 안내 문구를 고른다. */
    public static final String ADMIN_SOURCE = "qfieldcloud_organization_admin";

    private final AdminService adminService;
    private final AuthClient authClient;
    private final AdminAccessGuard adminAccessGuard;

    public AdminController(
            AdminService adminService,
            AuthClient authClient,
            AdminAccessGuard adminAccessGuard) {
        this.adminService = adminService;
        this.authClient = authClient;
        this.adminAccessGuard = adminAccessGuard;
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
        result.put("is_admin", adminAccessGuard.isAdmin(user));
        result.put("admin_source", ADMIN_SOURCE);
        return result;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        requireAdmin(authorization);
        return adminService.getOverview(refresh);
    }

    @GetMapping("/services")
    public Map<String, Object> services(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        requireAdmin(authorization);
        return adminService.getServiceStatuses(refresh);
    }

    @GetMapping("/members")
    public Map<String, Object> members(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        requireAdmin(authorization);
        return adminService.getMembersSummary();
    }

    @GetMapping("/openapi")
    public Map<String, Object> openapi(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "days", defaultValue = "14") int days) {
        requireAdmin(authorization);
        return adminService.getOpenApiUsage(days);
    }

    @GetMapping("/batches")
    public Map<String, Object> batches(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        requireAdmin(authorization);
        return adminService.getBatchStatuses(refresh);
    }

    private AuthUser requireAdmin(String authorization) {
        AuthUser user = authClient.requireUser(authorization);
        adminAccessGuard.requireAdmin(user);
        return user;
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
