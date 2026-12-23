package com.sjlab.admin.controller;

import com.sjlab.admin.auth.AdminAccessGuard;
import com.sjlab.admin.auth.AuthClient;
import com.sjlab.admin.auth.AuthUser;
import com.sjlab.admin.service.AdminService;
import com.sjlab.admin.service.DataBrowseService;
import com.sjlab.admin.service.DbHealthService;
import com.sjlab.admin.service.EstateCalendarService;
import com.sjlab.admin.service.DeployStatusService;
import com.sjlab.admin.service.FacilityRepairService;
import com.sjlab.admin.service.IntegrationStatusService;
import com.sjlab.admin.service.SiteCheckService;
import com.sjlab.admin.service.KeyPolicyService;
import com.sjlab.admin.service.NoticeService;
import com.sjlab.admin.service.TourMasker;
import com.sjlab.admin.service.VisitRecorder;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.Duration;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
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
    private final DataBrowseService dataBrowseService;
    private final AuthClient authClient;
    private final AdminAccessGuard adminAccessGuard;
    private final VisitRecorder visitRecorder;
    private final NoticeService noticeService;
    private final KeyPolicyService keyPolicyService;
    private final DbHealthService dbHealthService;
    private final SiteCheckService siteCheckService;
    private final FacilityRepairService facilityRepairService;
    private final EstateCalendarService estateCalendarService;
    private final DeployStatusService deployStatusService;
    private final IntegrationStatusService integrationStatusService;

    public AdminController(
            AdminService adminService,
            DataBrowseService dataBrowseService,
            AuthClient authClient,
            AdminAccessGuard adminAccessGuard,
            VisitRecorder visitRecorder,
            NoticeService noticeService,
            KeyPolicyService keyPolicyService,
            DbHealthService dbHealthService,
            SiteCheckService siteCheckService,
            FacilityRepairService facilityRepairService,
            EstateCalendarService estateCalendarService,
            DeployStatusService deployStatusService,
            IntegrationStatusService integrationStatusService) {
        this.adminService = adminService;
        this.dataBrowseService = dataBrowseService;
        this.authClient = authClient;
        this.adminAccessGuard = adminAccessGuard;
        this.visitRecorder = visitRecorder;
        this.noticeService = noticeService;
        this.keyPolicyService = keyPolicyService;
        this.dbHealthService = dbHealthService;
        this.siteCheckService = siteCheckService;
        this.facilityRepairService = facilityRepairService;
        this.estateCalendarService = estateCalendarService;
        this.deployStatusService = deployStatusService;
        this.integrationStatusService = integrationStatusService;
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

    /**
     * 배포 · 가동 현황(2026-12-23): 서비스마다 지금 떠 있는 판(이미지 태그) · 가동 시간 · 재시작 · 마지막 종료 이유 · 메모리.
     * 쿠버네티스 API 를 읽고, 클러스터 밖이면 Eureka 등록 시각만 준다. 둘러보기는 노드 · 인스턴스 이름을 가린다.
     */
    @GetMapping("/deploys")
    public Map<String, Object> deploys(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = deployStatusService.getStatus(refresh && admin);
        return admin ? data : TourMasker.deploys(data);
    }

    /**
     * 외부 연동 상태(2026-12-23): TMAP · 카카오 · 공공데이터포털 · QFieldCloud 를 부른 결과(오늘 호출 · 실패 · 마지막
     * 성공과 실패 이유 · 막힘 · 우리 쪽 하루 한도). 서비스마다 메모리에 센 기록을 Eureka 로 찾아 모은다.
     * 키 · 주소 · 사람 정보가 없어 둘러보기도 같은 값을 받는다. 다시 받기(refresh)는 관리자만 먹는다.
     */
    @GetMapping("/integrations")
    public Map<String, Object> integrations(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = integrationStatusService.getStatus(refresh && admin);
        return admin ? data : TourMasker.markOnly(data);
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
        Map<String, Object> data = withPolicies(adminService.getOpenApiUsage(days));
        return admin ? data : TourMasker.openApi(data);
    }

    /**
     * 키 목록 줄에 계정별 정지 · 한도를 붙인다(2026-12-22). 대시보드가 담아 두는 값은 건드리지 않게 복사본에 붙인다.
     * 정책 표가 없으면 {@code policy_ready:false} 만 알리고 목록은 그대로다(화면이 관리 버튼을 숨긴다).
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> withPolicies(Map<String, Object> source) {
        Map<String, Object> data = new LinkedHashMap<>(source);
        boolean ready = keyPolicyService.isReady();
        data.put("policy_ready", ready);
        if (ready && source.get("keys") instanceof List<?> list) {
            List<Map<String, Object>> keys = new ArrayList<>();
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    keys.add(new LinkedHashMap<>((Map<String, Object>) m));
                }
            }
            Map<String, Map<String, Object>> policies = keyPolicyService.listPolicies();
            KeyPolicyService.merge(keys, policies);
            data.put("keys", keys);
            data.put("suspended_owners",
                    policies.values().stream().filter(p -> Boolean.TRUE.equals(p.get("suspended"))).count());
        }
        return data;
    }

    /**
     * OpenAPI 계정 정지 · 하루 한도 바꾸기(2026-12-22). 관리자만.
     * 본문: {@code {"owner_username", "daily_quota": 숫자|null, "suspended": bool, "reason"}}.
     * 공개 API 서버가 호출마다 이 값을 읽으므로 바로 적용된다.
     */
    @PutMapping("/openapi/policy")
    public Map<String, Object> updateOpenApiPolicy(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthUser user = requireAdmin(authorization);
        return keyPolicyService.apply(body, user.username());
    }

    /** 공지 목록(관리자 페이지). 둘러보기는 쓴 사람을 가린다. */
    @GetMapping("/notices")
    public Map<String, Object> notices(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = noticeService.listForAdmin();
        return admin ? data : TourMasker.notices(data);
    }

    @PostMapping("/notices")
    public ResponseEntity<Map<String, Object>> createNotice(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthUser user = requireAdmin(authorization);
        return ResponseEntity.status(201).body(noticeService.create(body, user.username()));
    }

    @PutMapping("/notices/{noticeId}")
    public Map<String, Object> updateNotice(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("noticeId") long noticeId,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthUser user = requireAdmin(authorization);
        return noticeService.update(noticeId, body, user.username());
    }

    /** 내리기 — 지우지 않고 use_yn 만 바꾼다. */
    @DeleteMapping("/notices/{noticeId}")
    public ResponseEntity<Void> takeDownNotice(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable("noticeId") long noticeId) {
        AuthUser user = requireAdmin(authorization);
        noticeService.takeDown(noticeId, user.username());
        return ResponseEntity.noContent().build();
    }

    /**
     * 사이트에 띄울 공지(로그인 없이). 다섯 사이트의 로그인 확인 코드가 사이트를 열 때 부른다.
     * 글 · 종류 · 링크 · 끝 시각만 내보낸다. 표가 없거나 DB 가 멈춰도 빈 목록 200 이다.
     */
    @GetMapping("/notices/active")
    public ResponseEntity<Map<String, Object>> activeNotices(
            @RequestParam(name = "site", required = false) String site) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.maxAge(Duration.ofSeconds(30)).cachePublic())
                .body(Map.of("items", noticeService.active(site)));
    }

    @GetMapping("/batches")
    public Map<String, Object> batches(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = adminService.getBatchStatuses(refresh && admin);
        return admin ? data : TourMasker.markOnly(data);
    }

    /**
     * DB 상태판(2026-12-23): 크기 · 표별 용량 · 연결 수 · 지금 도는 쿼리 · 잠금 대기 · 캐시 적중률.
     * 30초 담아 두고 2분마다 뒤에서 다시 읽는다. 둘러보기는 DB 계정 · 프로그램 이름 · 쿼리 글을 가린다.
     */
    @GetMapping("/db")
    public Map<String, Object> db(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = dbHealthService.getHealth(refresh && admin);
        return admin ? data : TourMasker.db(data);
    }

    /**
     * 운영 사이트 점검(2026-12-23): 다섯 정적 사이트가 제 화면으로 뜨는지 · 스크립트 파일이 있는지 ·
     * 마지막 배포 시각 · https 인증서 남은 날을 본다. 공개 주소만 다루므로 둘러보기도 같은 값을 받는다.
     * 다시 점검(refresh)은 관리자만 먹는다.
     */
    @GetMapping("/sites")
    public Map<String, Object> sites(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = siteCheckService.getStatus(refresh && admin);
        return admin ? data : TourMasker.markOnly(data);
    }

    /**
     * 시설물 보수 처리 현황(2026-12-23): 현장조사에서 "보수 필요" 로 올라온 시설물의 내업 처리 상태 · 지역 · 월별 추세.
     * 시설명 · 주소는 지도 사이트에서 로그인한 누구나 보는 값이라 둘러보기도 같은 값을 받는다(담당자 이름 · 전화는 읽지 않는다).
     */
    @GetMapping("/facility-repairs")
    public Map<String, Object> facilityRepairs(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = facilityRepairService.getStatus(refresh && admin);
        return admin ? data : TourMasker.markOnly(data);
    }

    /**
     * 실거래 수집 달력(2026-12-23): 실거래 표 여덟 개의 거래 연월별 건수 · 빠진 달 · 적게 들어온 달 · 멈춘 수집.
     * 화면은 기다리지 않는다(마지막으로 센 값). 새로 고침은 관리자만, 최근 두 해를 뒤에서 다시 센다. 공개 자료의 건수라 둘러보기도 같은 값이다.
     */
    @GetMapping("/estate-calendar")
    public Map<String, Object> estateCalendar(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "refresh", defaultValue = "false") boolean refresh) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = estateCalendarService.getCalendar(refresh && admin);
        return admin ? data : TourMasker.markOnly(data);
    }

    /** 데이터 관리: 열 수 있는 표 목록. 줄을 고치거나 지우지 않는다. */
    @GetMapping("/data/tables")
    public Map<String, Object> dataTables(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = dataBrowseService.listTables();
        return admin ? data : TourMasker.markOnly(data);
    }

    /**
     * 데이터 관리: 고른 표의 줄. 한 쪽에 50줄.
     * 실거래 표는 year · month · sgg_cd 가 있어야 읽는다. 단지 표는 missing_coord=true 이면 좌표 없는 줄만 본다.
     * 둘러보기는 이름 · 주소 · 좌표 · 전화를 가린다.
     */
    @GetMapping("/data/rows")
    public Map<String, Object> dataRows(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "table") String table,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "q", required = false) String q,
            @RequestParam(name = "year", required = false) Integer year,
            @RequestParam(name = "month", required = false) Integer month,
            @RequestParam(name = "sgg_cd", required = false) String sggCd,
            @RequestParam(name = "missing_coord", defaultValue = "false") boolean missingCoord) {
        boolean admin = isAdmin(authorization);
        Map<String, Object> data = dataBrowseService.listRows(table, page, q, year, month, sggCd, missingCoord);
        return admin ? data : TourMasker.dataRows(data);
    }

    /** 바꾸는 요청은 관리자만 — 둘러보기 계정은 403. */
    private AuthUser requireAdmin(String authorization) {
        AuthUser user = authClient.requireUser(authorization);
        if (!adminAccessGuard.isAdmin(user)) {
            throw new ForbiddenException("ADMIN_ONLY", "관리자만 바꿀 수 있습니다. 둘러보기 모드에서는 보기만 됩니다.");
        }
        return user;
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

    public static class BadRequestException extends RuntimeException {
        public final String code;

        public BadRequestException(String code, String message) {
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
