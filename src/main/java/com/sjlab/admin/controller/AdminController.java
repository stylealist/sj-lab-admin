package com.sjlab.admin.controller;

import com.sjlab.admin.auth.AdminAccessGuard;
import com.sjlab.admin.auth.AuthClient;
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
 * 관리자 여부를 알리며, 나머지 모든 데이터 엔드포인트는 관리자 계정({@code ADMIN_USERNAMES})만
 * 접근할 수 있다.
 */
@RestController
public class AdminController {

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
        String username = authClient.requireUsername(authorization);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("username", username);
        result.put("is_admin", adminAccessGuard.isAdmin(username));
        result.put("admin_list_configured", adminAccessGuard.isConfigured());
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

    private String requireAdmin(String authorization) {
        String username = authClient.requireUsername(authorization);
        adminAccessGuard.requireAdmin(username);
        return username;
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
