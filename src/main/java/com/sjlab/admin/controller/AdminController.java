package com.sjlab.admin.controller;

import com.sjlab.admin.auth.AdminAccessGuard;
import com.sjlab.admin.auth.AuthClient;
import com.sjlab.admin.auth.AuthUser;
import com.sjlab.admin.service.AdminService;
import com.sjlab.admin.service.TourMasker;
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
