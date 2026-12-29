package com.sjlab.admin.service;

import com.sjlab.admin.controller.AdminController;
import com.sjlab.admin.mapper.AdminMapper;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * 관리자 페이지 집계 서비스 (읽기 전용).
 *
 * <p>DB 접속 정보가 없거나 일부 스키마·표에 권한이 없어도 502 로 무너지지 않고,
 * 읽을 수 있는 항목만 모아 보여 주고 나머지는 상태 표식으로 알린다.
 */
@Service
public class AdminService {

    private static final Logger log = LoggerFactory.getLogger(AdminService.class);
    private static final long BATCH_CACHE_TTL_MS = 60_000L;
    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));

    private static final List<MapTableSpec> MAP_TABLES = List.of(
            new MapTableSpec("cctv_info", "map.cctv_info", "도로 CCTV", "ITS API"),
            new MapTableSpec("bus_stop_info", "map.bus_stop_info", "버스정류장", "국토부 공공데이터"),
            new MapTableSpec("convenience_store", "map.convenience_store", "편의점", "생활안전지도"),
            new MapTableSpec("hospital", "map.hospital", "병원", "국립중앙의료원"),
            new MapTableSpec("pharmacy", "map.pharmacy", "약국", "국립중앙의료원"),
            new MapTableSpec("government_office", "map.government_office", "관공서", "생활안전지도"),
            new MapTableSpec("school", "map.school", "초·중·고 학교", "공공데이터 표준"),
            new MapTableSpec("park", "map.park", "도시공원", "공공데이터 표준"),
            new MapTableSpec("library", "map.library", "도서관", "공공데이터 표준"),
            new MapTableSpec("market", "map.market", "전통시장", "공공데이터 표준"),
            new MapTableSpec("mart", "map.mart", "대형마트·백화점", "행정안전부 대규모점포"),
            new MapTableSpec("daycare", "map.daycare", "어린이집", "공공데이터 표준")
    );

    private final ObjectProvider<AdminMapper> mapperProvider;
    private final ServiceStatusService serviceStatusService;
    private final AiIndexStatusService aiIndexStatusService;

    private final Executor queryExecutor;
    private final Executor refreshExecutor;

    /**
     * 담아 둔 값을 얼마나 오래까지 먼저 줄지(2026-12-22). {@link AdminWarmup} 이 2분마다 뒤에서 새로 채우므로
     * 보통은 2분 안쪽 값이다. 30분은 그 채우기가 멈췄을 때 너무 묵은 값을 보여 주지 않으려는 상한이다.
     */
    private static final long MAX_STALE_MS = 30 * 60_000L;

    /** 만료돼도 30분 안이면 담아 둔 값을 먼저 주고 뒤에서 다시 센다(2026-12-22). */
    private final StaleCache<Map<String, Object>> batchCache =
            new StaleCache<>("배치 현황", BATCH_CACHE_TTL_MS, MAX_STALE_MS);

    /*
     * 대시보드가 쓰는 회원 · OpenAPI · 접속 숫자도 담아 둔다(2026-12-22). 전에는 대시보드를 열 때마다 DB 를 읽어
     * 서버가 막 떴을 때나 한동안 아무도 안 본 뒤에는 첫 화면이 몇 초 걸렸다. 탭 화면은 그대로 바로 읽는다.
     */
    private final StaleCache<Map<String, Object>> overviewMembersCache =
            new StaleCache<>("대시보드 회원", BATCH_CACHE_TTL_MS, MAX_STALE_MS);
    private final StaleCache<Map<String, Object>> overviewOpenApiCache =
            new StaleCache<>("대시보드 OpenAPI", BATCH_CACHE_TTL_MS, MAX_STALE_MS);
    private final StaleCache<Map<String, Object>> overviewVisitsCache =
            new StaleCache<>("대시보드 접속", BATCH_CACHE_TTL_MS, MAX_STALE_MS);

    public AdminService(
            ObjectProvider<AdminMapper> mapperProvider,
            ServiceStatusService serviceStatusService,
            AiIndexStatusService aiIndexStatusService,
            @Qualifier("adminQueryExecutor") Executor queryExecutor,
            @Qualifier("adminRefreshExecutor") Executor refreshExecutor) {
        this.mapperProvider = mapperProvider;
        this.serviceStatusService = serviceStatusService;
        this.aiIndexStatusService = aiIndexStatusService;
        this.queryExecutor = queryExecutor;
        this.refreshExecutor = refreshExecutor;
    }

    /**
     * 대시보드가 쓰는 값을 뒤에서 미리 채운다. 기동 직후와 그 뒤 2분마다 부른다({@link AdminWarmup}).
     * 배치는 표별 조회를 조회 일꾼에 나눠 맡기므로 새로 고침 일꾼에서 돌리고,
     * 회원 · OpenAPI · 접속은 조회 하나씩이라 조회 일꾼에서 배치와 함께 돌린다.
     */
    public void warm() {
        AdminMapper mapper = mapperProvider.getIfAvailable();
        if (mapper != null) {
            batchCache.warm(() -> collectBatchStatuses(mapper), refreshExecutor);
            overviewMembersCache.warm(this::getMembersSummary, queryExecutor);
            overviewOpenApiCache.warm(() -> getOpenApiUsage(14), queryExecutor);
            overviewVisitsCache.warm(() -> getVisits(7), queryExecutor);
        }
    }

    /** 서비스 가동 및 DB 준비 여부, 관리자 판정 기준(비인증 공개 헬스용 — 계정 이름은 담지 않는다). */
    public Map<String, Object> getStatus() {
        AdminMapper mapper = mapperProvider.getIfAvailable();
        boolean dbConfigured = mapper != null;
        boolean dbReady = false;
        String dbReason = null;

        if (!dbConfigured) {
            dbReason = "NOT_CONFIGURED";
        } else {
            try {
                Integer ping = mapper.selectPing();
                dbReady = ping != null && ping == 1;
                if (!dbReady) {
                    dbReason = "CONNECT_FAILED";
                }
            } catch (Exception e) {
                log.warn("관리자 DB 연결 확인 실패: {}", e.getClass().getSimpleName());
                dbReason = "CONNECT_FAILED";
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", true);
        result.put("db_configured", dbConfigured);
        result.put("db_ready", dbReady);
        if (dbReason != null) {
            result.put("db_reason", dbReason);
        }
        result.put("admin_source", AdminController.ADMIN_SOURCE);
        result.put("checked_at", KST_FMT.format(Instant.now()));
        return result;
    }

    /** 종합 대시보드 상단 요약(서비스 + 회원 + OpenAPI + 배치 핵심 지표). */
    public Map<String, Object> getOverview(boolean refresh) {
        // 다섯 묶음은 서로 기다릴 일이 없어 함께 읽는다(2026-12-22). 차례로 읽으면 합이 걸리고, 함께 읽으면 가장 느린 하나만 걸린다.
        // 배치는 요청 스레드에서 센다 — 배치 안의 표별 조회가 조회 일꾼을 쓰므로 일꾼이 일꾼을 기다리지 않게 한다.
        CompletableFuture<Map<String, Object>> servicesFuture =
                async(() -> serviceStatusService.getServiceStatuses(refresh));
        // 세 묶음의 저장 칸은 조회 하나만 하므로 조회 일꾼 안에서 기다려도 일꾼끼리 물리지 않는다.
        CompletableFuture<Map<String, Object>> membersFuture =
                async(() -> overviewMembersCache.get(refresh, this::getMembersSummary, refreshExecutor));
        CompletableFuture<Map<String, Object>> openapiFuture =
                async(() -> overviewOpenApiCache.get(refresh, () -> getOpenApiUsage(14), refreshExecutor));
        CompletableFuture<Map<String, Object>> visitsFuture =
                async(() -> overviewVisitsCache.get(refresh, () -> getVisits(7), refreshExecutor));
        Map<String, Object> batches = getBatchStatuses(refresh);
        Map<String, Object> services = servicesFuture.join();
        Map<String, Object> members = membersFuture.join();
        Map<String, Object> openapi = openapiFuture.join();
        Map<String, Object> visits = visitsFuture.join();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked_at", KST_FMT.format(Instant.now()));
        result.put("services", services.get("summary"));
        result.put("members", members.get("summary"));
        result.put("members_ready", members.get("ready"));
        result.put("openapi", openapi.get("summary"));
        result.put("openapi_ready", openapi.get("ready"));
        result.put("batches", batches.get("summary"));
        result.put("batches_ready", batches.get("ready"));
        result.put("visits", visits.get("summary"));
        result.put("visits_ready", visits.get("ready"));
        return result;
    }

    private static final Map<String, String> SITE_LABELS = Map.of(
            "hub", "허브",
            "map", "시설물 관리(지도)",
            "estate", "임장 노트",
            "openapi", "API 센터",
            "admin", "관리자 페이지",
            "login", "로그인 화면");

    /** 사람별 · 최근 접속 목록 길이. */
    private static final int VISIT_PEOPLE_LIMIT = 100;
    private static final int VISIT_RECENT_LIMIT = 100;

    /**
     * 사이트 접속 현황 (stats.site_visit). 아이디 · IP 칸이 있으면 사람별 · 최근 접속 목록도 담는다
     * (2026-12-18). 둘러보기 응답은 컨트롤러가 {@link TourMasker#visits} 로 가린다.
     */
    public Map<String, Object> getVisits(int rawDays) {
        int days = Math.max(1, Math.min(90, rawDays));
        AdminMapper mapper = mapperProvider.getIfAvailable();
        if (mapper == null) {
            return notConfiguredSection("DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
        }
        if (!isAccessible(mapper, "stats.site_visit")) {
            Map<String, Object> empty = notConfiguredSection(
                    "접속 기록 표(stats.site_visit)가 없거나 조회 권한이 없습니다. sj-lab/db/stats/stats_site_visit.sql 을 실행하면 쌓이기 시작합니다.");
            empty.put("reason", "TABLE_MISSING");
            return empty;
        }

        Map<String, Object> raw = safeMap(() -> mapper.selectVisitSummary(days));
        long periodViews = num(raw.get("period_views"));
        long mobileViews = num(raw.get("period_mobile_views"));
        double mobileRate = periodViews > 0 ? Math.round((mobileViews * 1000.0) / periodViews) / 10.0 : 0.0;

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("days", days);
        summary.put("today_views", num(raw.get("today_views")));
        summary.put("today_visitors", num(raw.get("today_visitors")));
        summary.put("today_login_views", num(raw.get("today_login_views")));
        summary.put("period_views", periodViews);
        summary.put("period_visitor_days", num(raw.get("period_visitor_days")));
        summary.put("period_mobile_views", mobileViews);
        summary.put("period_desktop_views", Math.max(0, periodViews - mobileViews));
        summary.put("mobile_rate", mobileRate);
        summary.put("period_login_views", num(raw.get("period_login_views")));
        summary.put("period_login_visitor_days", num(raw.get("period_login_visitor_days")));
        summary.put("first_date", strOrNull(raw.get("first_date")));

        List<Map<String, Object>> bySite = new ArrayList<>();
        for (Map<String, Object> row : safeList(() -> mapper.selectVisitBySite(days))) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put("label", SITE_LABELS.getOrDefault(str(row.get("site")), str(row.get("site"))));
            bySite.add(copy);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", true);
        result.put("days", days);
        result.put("checked_at", KST_FMT.format(Instant.now()));
        result.put("summary", summary);
        result.put("daily", safeList(() -> mapper.selectVisitDaily(days)));
        result.put("by_site", bySite);

        boolean identity = safeInt(() -> mapper.selectVisitIdentityColumns()) == 2;
        result.put("identity_ready", identity);
        if (identity) {
            List<Map<String, Object>> people = new ArrayList<>();
            for (Map<String, Object> row : safeList(() -> mapper.selectVisitPeople(days, VISIT_PEOPLE_LIMIT))) {
                Map<String, Object> copy = new LinkedHashMap<>(row);
                List<String> labels = new ArrayList<>();
                for (String site : str(row.get("sites")).split(",")) {
                    if (!site.isBlank()) {
                        labels.add(SITE_LABELS.getOrDefault(site, site));
                    }
                }
                copy.put("site_labels", labels);
                people.add(copy);
            }
            List<Map<String, Object>> recent = new ArrayList<>();
            for (Map<String, Object> row : safeList(() -> mapper.selectVisitRecent(VISIT_RECENT_LIMIT))) {
                Map<String, Object> copy = new LinkedHashMap<>(row);
                copy.put("label", SITE_LABELS.getOrDefault(str(row.get("site")), str(row.get("site"))));
                recent.add(copy);
            }
            result.put("people", people);
            result.put("recent", recent);
        }
        return result;
    }

    private static int safeInt(java.util.function.Supplier<Integer> supplier) {
        try {
            Integer value = supplier.get();
            return value == null ? 0 : value;
        } catch (Exception e) {
            return 0;
        }
    }

    public Map<String, Object> getServiceStatuses(boolean refresh) {
        return serviceStatusService.getServiceStatuses(refresh);
    }

    /** 회원 현황 조회 (member 스키마). */
    public Map<String, Object> getMembersSummary() {
        AdminMapper mapper = mapperProvider.getIfAvailable();
        if (mapper == null) {
            return notConfiguredSection("DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
        }

        boolean favReady = isAccessible(mapper, "member.estate_favorite");
        boolean recentReady = isAccessible(mapper, "member.estate_recent");
        boolean noteReady = isAccessible(mapper, "member.estate_note");
        boolean reviewReady = isAccessible(mapper, "member.estate_review");
        boolean planReady = isAccessible(mapper, "member.estate_visit_plan");
        boolean kakaoReady = isAccessible(mapper, "member.estate_kakao");
        // 임장 기록의 사진 · 동영상과 본 매물(2026-12-24). 임장 노트에 생긴 뒤 관리자에서 빠져 있었다.
        boolean fileReady = isAccessible(mapper, "member.estate_review_file");
        boolean listingReady = isAccessible(mapper, "member.estate_review_listing");

        Map<String, Boolean> tables = new LinkedHashMap<>();
        tables.put("estate_favorite", favReady);
        tables.put("estate_recent", recentReady);
        tables.put("estate_note", noteReady);
        tables.put("estate_review", reviewReady);
        tables.put("estate_visit_plan", planReady);
        tables.put("estate_kakao", kakaoReady);
        tables.put("estate_review_file", fileReady);
        tables.put("estate_review_listing", listingReady);

        boolean anyReady = favReady || recentReady || noteReady || reviewReady || planReady || kakaoReady;
        if (!anyReady) {
            Map<String, Object> empty = notConfiguredSection("member 스키마의 표가 없거나 조회 권한이 없습니다.");
            empty.put("tables", tables);
            return empty;
        }

        Map<String, UserActivity> userMap = new LinkedHashMap<>();
        long favoriteTotal = 0;
        long recentTotal = 0;
        long noteTotal = 0;
        long reviewTotal = 0;
        long planTotal = 0;
        long kakaoLinkedTotal = 0;
        long fileTotal = 0;
        long listingTotal = 0;

        if (favReady) {
            for (Map<String, Object> row : safeList(() -> mapper.selectFavoriteByUser())) {
                UserActivity user = getOrCreateUser(userMap, str(row.get("username")));
                long cnt = num(row.get("cnt"));
                user.favoriteCount = cnt;
                user.touch(str(row.get("last_at")));
                favoriteTotal += cnt;
            }
        }
        if (recentReady) {
            for (Map<String, Object> row : safeList(() -> mapper.selectRecentByUser())) {
                UserActivity user = getOrCreateUser(userMap, str(row.get("username")));
                long cnt = num(row.get("cnt"));
                user.recentCount = cnt;
                user.touch(str(row.get("last_at")));
                recentTotal += cnt;
            }
        }
        if (noteReady) {
            for (Map<String, Object> row : safeList(() -> mapper.selectNoteByUser())) {
                UserActivity user = getOrCreateUser(userMap, str(row.get("username")));
                long cnt = num(row.get("cnt"));
                user.noteCount = cnt;
                user.touch(str(row.get("last_at")));
                noteTotal += cnt;
            }
        }
        if (reviewReady) {
            for (Map<String, Object> row : safeList(() -> mapper.selectReviewByUser())) {
                UserActivity user = getOrCreateUser(userMap, str(row.get("username")));
                long cnt = num(row.get("cnt"));
                user.reviewCount = cnt;
                user.touch(str(row.get("last_at")));
                reviewTotal += cnt;
            }
        }
        if (planReady) {
            for (Map<String, Object> row : safeList(() -> mapper.selectPlanByUser())) {
                UserActivity user = getOrCreateUser(userMap, str(row.get("username")));
                long cnt = num(row.get("cnt"));
                user.planCount = cnt;
                user.touch(str(row.get("last_at")));
                planTotal += cnt;
            }
        }
        if (kakaoReady) {
            for (Map<String, Object> row : safeList(() -> mapper.selectKakaoByUser())) {
                UserActivity user = getOrCreateUser(userMap, str(row.get("username")));
                boolean enabled = Boolean.TRUE.equals(row.get("enabled"));
                user.kakaoLinked = true;
                user.kakaoEnabled = enabled;
                user.touch(str(row.get("linked_at")));
                user.touch(str(row.get("last_sent_at")));
                if (enabled) {
                    kakaoLinkedTotal++;
                }
            }
        }

        if (fileReady) {
            for (Map<String, Object> row : safeList(() -> mapper.selectReviewFileByUser())) {
                UserActivity user = getOrCreateUser(userMap, str(row.get("username")));
                long cnt = num(row.get("cnt"));
                user.fileCount = cnt;
                user.touch(str(row.get("last_at")));
                fileTotal += cnt;
            }
        }
        if (listingReady) {
            for (Map<String, Object> row : safeList(() -> mapper.selectReviewListingByUser())) {
                UserActivity user = getOrCreateUser(userMap, str(row.get("username")));
                long cnt = num(row.get("cnt"));
                user.listingCount = cnt;
                user.touch(str(row.get("last_at")));
                listingTotal += cnt;
            }
        }

        List<Map<String, Object>> users = userMap.values().stream()
                .sorted(Comparator.comparing((UserActivity u) -> u.lastActivityAt == null ? "" : u.lastActivityAt)
                        .reversed()
                        .thenComparing(u -> u.username))
                .limit(100)
                .map(UserActivity::toMap)
                .toList();

        List<Map<String, Object>> recentActivities = new ArrayList<>();
        if (favReady) {
            recentActivities.addAll(safeList(() -> mapper.selectRecentFavorites(10)));
        }
        if (reviewReady) {
            recentActivities.addAll(safeList(() -> mapper.selectRecentReviews(10)));
        }
        if (planReady) {
            recentActivities.addAll(safeList(() -> mapper.selectRecentPlans(10)));
        }
        recentActivities.sort(Comparator.comparing(
                (Map<String, Object> m) -> str(m.get("happened_at"))).reversed());
        if (recentActivities.size() > 20) {
            recentActivities = new ArrayList<>(recentActivities.subList(0, 20));
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("active_users", userMap.size());
        summary.put("favorite_count", favoriteTotal);
        summary.put("recent_count", recentTotal);
        summary.put("note_count", noteTotal);
        summary.put("review_count", reviewTotal);
        summary.put("plan_count", planTotal);
        summary.put("kakao_linked_count", kakaoLinkedTotal);
        summary.put("review_file_count", fileTotal);
        summary.put("review_listing_count", listingTotal);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", true);
        result.put("checked_at", KST_FMT.format(Instant.now()));
        result.put("summary", summary);
        result.put("tables", tables);
        result.put("users", users);
        result.put("recent_activities", recentActivities);
        return result;
    }

    /** OpenAPI 키·사용량 현황 (api 스키마). */
    public Map<String, Object> getOpenApiUsage(int rawDays) {
        int days = Math.max(1, Math.min(90, rawDays));
        AdminMapper mapper = mapperProvider.getIfAvailable();
        if (mapper == null) {
            return notConfiguredSection("DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
        }

        boolean keyReady = isAccessible(mapper, "api.openapi_api_key");
        boolean usageReady = isAccessible(mapper, "api.openapi_api_usage");

        if (!keyReady && !usageReady) {
            return notConfiguredSection("api 스키마의 OpenAPI 표가 없거나 조회 권한이 없습니다.");
        }

        Map<String, Object> keySummary =
                keyReady ? safeMap(() -> mapper.selectOpenApiKeySummary()) : Map.of();
        Map<String, Object> usageSummary =
                usageReady ? safeMap(() -> mapper.selectOpenApiUsageSummary(days)) : Map.of();

        long periodCalls = num(usageSummary.get("period_calls"));
        long errorCalls = num(usageSummary.get("error_calls"));
        double errorRate = periodCalls > 0 ? Math.round((errorCalls * 1000.0) / periodCalls) / 10.0 : 0.0;

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("days", days);
        summary.put("total_keys", num(keySummary.get("total_keys")));
        summary.put("active_keys", num(keySummary.get("active_keys")));
        summary.put("revoked_keys", num(keySummary.get("revoked_keys")));
        summary.put("owner_count", num(keySummary.get("owner_count")));
        summary.put("today_calls", num(usageSummary.get("today_calls")));
        summary.put("period_calls", periodCalls);
        summary.put("error_calls", errorCalls);
        summary.put("error_rate", errorRate);
        summary.put("avg_elapsed_ms", num(usageSummary.get("avg_elapsed_ms")));

        List<Map<String, Object>> daily =
                usageReady ? safeList(() -> mapper.selectOpenApiDailyUsage(days)) : List.of();
        List<Map<String, Object>> byApi =
                usageReady ? safeList(() -> mapper.selectOpenApiByApi(days)) : List.of();
        List<Map<String, Object>> keys =
                (keyReady && usageReady) ? safeList(() -> mapper.selectOpenApiKeys(days)) : List.of();

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", true);
        result.put("key_ready", keyReady);
        result.put("usage_ready", usageReady);
        result.put("days", days);
        result.put("checked_at", KST_FMT.format(Instant.now()));
        result.put("summary", summary);
        result.put("daily", daily);
        result.put("by_api", byApi);
        result.put("keys", keys);
        return result;
    }

    /** 배치 수집 표별 적재 현황 (estate / map / qfield). 60초 캐시. */
    public Map<String, Object> getBatchStatuses(boolean refresh) {
        AdminMapper mapper = mapperProvider.getIfAvailable();
        if (mapper == null) {
            return notConfiguredSection("DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
        }
        return batchCache.get(refresh, () -> collectBatchStatuses(mapper), refreshExecutor);
    }

    /** 조회 일꾼에 맡긴다. 실패해도 그 묶음만 빈 값이 되게 감싼다(한 묶음 때문에 대시보드 전체가 무너지지 않게). */
    private CompletableFuture<Map<String, Object>> async(Supplier<Map<String, Object>> task) {
        return CompletableFuture.supplyAsync(task, queryExecutor).exceptionally(e -> {
            log.warn("대시보드 묶음 조회 실패: {}", e.getClass().getSimpleName());
            return notConfiguredSection("조회에 실패했습니다.");
        });
    }

    private Map<String, Object> collectBatchStatuses(AdminMapper mapper) {
        // 표 26개를 차례로 세면 1초가 넘어 조회 일꾼 넷이 나눠 센다(2026-12-22, 2026-12-24 에 17개 → 25개). 순서는 아래 목록 그대로 둔다.
        List<Supplier<Map<String, Object>>> tasks = new ArrayList<>();

        // 1) 부동산 실거래 (추정 건수 + 최신 월 적재 시각 — 전수 스캔 방지)
        tasks.add(() -> buildEstateTradeBatch(mapper, "apt_trade", "estate.apt_trade", "아파트 매매 실거래"));
        tasks.add(() -> buildEstateTradeBatch(mapper, "apt_rent", "estate.apt_rent", "아파트 전월세 실거래"));
        tasks.add(() -> buildEstateTradeBatch(mapper, "offi_trade", "estate.offi_trade", "오피스텔 매매 실거래"));
        tasks.add(() -> buildEstateTradeBatch(mapper, "offi_rent", "estate.offi_rent", "오피스텔 전월세 실거래"));
        // 연립다세대 · 단독다가구도 임장 노트 탭으로 열려 있는데 여기서 빠져 있었다(2026-12-24).
        tasks.add(() -> buildEstateTradeBatch(mapper, "rh_trade", "estate.rh_trade", "연립다세대 매매 실거래"));
        tasks.add(() -> buildEstateTradeBatch(mapper, "rh_rent", "estate.rh_rent", "연립다세대 전월세 실거래"));
        tasks.add(() -> buildEstateTradeBatch(mapper, "sh_trade", "estate.sh_trade", "단독다가구 매매 실거래"));
        tasks.add(() -> buildEstateTradeBatch(mapper, "sh_rent", "estate.sh_rent", "단독다가구 전월세 실거래"));
        tasks.add(() -> buildComplexBatch(mapper, "apt_complex", "estate.apt_complex", "아파트 단지 · 좌표"));
        tasks.add(() -> buildComplexBatch(mapper, "offi_complex", "estate.offi_complex", "오피스텔 단지 · 좌표"));
        tasks.add(() -> buildEstimatedComplexBatch(mapper, "estate.rh_complex", "연립다세대 단지 · 좌표"));
        // 단지 기본 정보(K-apt, 2026-12-28). 표가 없으면 "표 없음" 줄로 선다(만들기 전에도 무엇이 남았는지 보이게).
        tasks.add(() -> buildKaptBatch(mapper));

        // 2) 지도 · 주변시설 공공데이터 배치 (map 스키마)
        for (MapTableSpec spec : MAP_TABLES) {
            tasks.add(() -> buildMapBatch(mapper, spec));
        }

        // 3) 현장조사 통합 뷰 (qfield 스키마 — 권한이 있을 때만 표시)
        tasks.add(() -> buildQfieldBatch(mapper));
        tasks.add(() -> buildOfficeWorkBatch(mapper));

        List<CompletableFuture<Map<String, Object>>> futures = new ArrayList<>();
        for (Supplier<Map<String, Object>> task : tasks) {
            futures.add(CompletableFuture.supplyAsync(task, queryExecutor));
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (CompletableFuture<Map<String, Object>> future : futures) {
            items.add(future.join());
        }
        // 4) AI 색인 (표가 아니라 fast-api-ai 서버 메모리. DB 를 읽지 않는다)
        items.addAll(aiIndexStatusService.batchRows());

        long totalRows = 0;
        int okCount = 0;
        int emptyCount = 0;
        int unavailableCount = 0;

        for (Map<String, Object> item : items) {
            String state = str(item.get("status"));
            if ("OK".equals(state)) {
                okCount++;
                // AI 색인의 단지 수는 표에 쌓인 건수가 아니라 합계에 넣지 않는다.
                if (!AiIndexStatusService.DOMAIN.equals(item.get("domain"))) {
                    totalRows += num(item.get("row_count"));
                }
            } else if ("EMPTY".equals(state)) {
                emptyCount++;
            } else {
                unavailableCount++;
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_tables", items.size());
        summary.put("ok_tables", okCount);
        summary.put("empty_tables", emptyCount);
        summary.put("unavailable_tables", unavailableCount);
        summary.put("total_rows", totalRows);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", true);
        result.put("checked_at", KST_FMT.format(Instant.now()));
        result.put("summary", summary);
        result.put("items", items);
        return result;
    }

    private Map<String, Object> buildEstateTradeBatch(
            AdminMapper mapper, String kind, String tableName, String label) {
        Map<String, Object> item = baseBatchRow("부동산", tableName, label, "국토부 실거래 API", true);
        if (!isAccessible(mapper, tableName)) {
            item.put("status", "UNAVAILABLE");
            item.put("note", "표 없음 또는 조회 권한 없음");
            return item;
        }
        try {
            Long est = mapper.selectTableRowEstimate(tableName);
            long rows = est == null ? 0L : est;
            Map<String, Object> bound = mapper.selectEstateLatestBound(kind);
            String latestPeriod = null;
            String lastUpdated = null;
            if (bound != null && bound.get("deal_year") != null && bound.get("deal_month") != null) {
                int y = ((Number) bound.get("deal_year")).intValue();
                int m = ((Number) bound.get("deal_month")).intValue();
                latestPeriod = String.format("%04d-%02d", y, m);
                lastUpdated = mapper.selectEstateLatestLoad(kind, y, m);
            }
            item.put("row_count", rows);
            item.put("last_updated_at", lastUpdated);
            item.put("status", rows > 0 ? "OK" : "EMPTY");
            item.put("note", latestPeriod != null ? "최신 거래월 " + latestPeriod + " (추정 건수)" : "데이터 없음");
        } catch (Exception e) {
            log.warn("배치 조회 실패 {}: {}", tableName, e.getClass().getSimpleName());
            item.put("status", "ERROR");
            item.put("note", "조회 실패: " + e.getClass().getSimpleName());
        }
        return item;
    }

    private Map<String, Object> buildComplexBatch(AdminMapper mapper, String kind, String tableName, String label) {
        Map<String, Object> item = baseBatchRow("부동산", tableName, label, "단지 동기화 + 지오코딩", false);
        if (!isAccessible(mapper, tableName)) {
            item.put("status", "UNAVAILABLE");
            item.put("note", "표 없음 또는 조회 권한 없음");
            return item;
        }
        try {
            Map<String, Object> stats = mapper.selectComplexBatchStats(kind);
            long total = num(stats.get("total_rows"));
            long geocoded = num(stats.get("geocoded_rows"));
            double ratio = total > 0 ? Math.round((geocoded * 1000.0) / total) / 10.0 : 0.0;
            item.put("row_count", total);
            item.put("last_updated_at", strOrNull(stats.get("last_updated_at")));
            item.put("status", total > 0 ? "OK" : "EMPTY");
            item.put("note", String.format("좌표 보유 %,d건 (%.1f%%)", geocoded, ratio));
        } catch (Exception e) {
            log.warn("배치 조회 실패 {}: {}", tableName, e.getClass().getSimpleName());
            item.put("status", "ERROR");
            item.put("note", "조회 실패: " + e.getClass().getSimpleName());
        }
        return item;
    }

    /**
     * 단지 기본 정보(K-apt, 2026-12-28). 1.9만 줄 남짓이라 끝까지 센다. 기본 정보를 받은 수 · 실거래 단지와
     * 맞춘 수를 함께 적어 "수집은 됐는데 맞추기가 안 됐다" 를 이 줄에서 바로 본다.
     */
    private Map<String, Object> buildKaptBatch(AdminMapper mapper) {
        String tableName = "estate.apt_kapt";
        Map<String, Object> item = baseBatchRow("부동산", tableName, "아파트 단지 기본 정보(K-apt)", "공동주택 단지 목록 · 기본 정보 API", false);
        if (!isAccessible(mapper, tableName)) {
            item.put("status", "UNAVAILABLE");
            item.put("note", "표 없음 또는 조회 권한 없음");
            return item;
        }
        try {
            Map<String, Object> stats = mapper.selectKaptBatchStats();
            long total = num(stats.get("total_rows"));
            long basis = num(stats.get("basis_ok"));
            long matched = num(stats.get("matched"));
            item.put("row_count", total);
            item.put("last_updated_at", strOrNull(stats.get("last_updated_at")));
            item.put("status", total > 0 ? "OK" : "EMPTY");
            item.put("note", String.format("기본 정보 %,d건 · 실거래 단지와 맞춤 %,d건", basis, matched));
        } catch (Exception e) {
            log.warn("배치 조회 실패 {}: {}", tableName, e.getClass().getSimpleName());
            item.put("status", "ERROR");
            item.put("note", "조회 실패: " + e.getClass().getSimpleName());
        }
        return item;
    }

    /**
     * 연립다세대 단지 표는 26만 줄(350MB)이라 끝까지 세면 2분마다 5~18초가 든다(2026-12-24 실측).
     * 건수만 통계로 어림하고 좌표 비율은 세지 않는다 — 진행률은 임장 노트 서버가 10분마다 따로 센다.
     */
    private Map<String, Object> buildEstimatedComplexBatch(AdminMapper mapper, String tableName, String label) {
        Map<String, Object> item = baseBatchRow("부동산", tableName, label, "단지 동기화 + 지오코딩", true);
        if (!isAccessible(mapper, tableName)) {
            item.put("status", "UNAVAILABLE");
            item.put("note", "표 없음 또는 조회 권한 없음");
            return item;
        }
        try {
            Long est = mapper.selectTableRowEstimate(tableName);
            long rows = est == null ? 0L : est;
            item.put("row_count", rows);
            item.put("status", rows > 0 ? "OK" : "EMPTY");
            item.put("note", "추정 건수 (표가 커서 좌표 비율은 세지 않음)");
        } catch (Exception e) {
            log.warn("배치 조회 실패 {}: {}", tableName, e.getClass().getSimpleName());
            item.put("status", "ERROR");
            item.put("note", "조회 실패: " + e.getClass().getSimpleName());
        }
        return item;
    }

    /** 시설물 내업 기록(웹에서 쌓는 표). 담당자 칸은 읽지 않는다 — 건수 · 마지막 기록 시각만. */
    private Map<String, Object> buildOfficeWorkBatch(AdminMapper mapper) {
        String tableName = "map.facility_office_work";
        Map<String, Object> item = baseBatchRow("현장 시설물", tableName, "시설물 내업 기록", "시설물 관리 내업 화면", false);
        if (!isAccessible(mapper, tableName)) {
            item.put("status", "UNAVAILABLE");
            item.put("note", "표 없음 또는 조회 권한 없음");
            return item;
        }
        try {
            Map<String, Object> stats = mapper.selectOfficeWorkBatchStats();
            long rows = num(stats.get("row_count"));
            item.put("row_count", rows);
            item.put("last_updated_at", strOrNull(stats.get("last_updated_at")));
            item.put("status", rows > 0 ? "OK" : "EMPTY");
            item.put("note", rows > 0 ? "사용 중 " + String.format("%,d", num(stats.get("active_count"))) + "건" : "기록 0건");
        } catch (Exception e) {
            log.warn("배치 조회 실패 {}: {}", tableName, e.getClass().getSimpleName());
            item.put("status", "ERROR");
            item.put("note", "조회 실패: " + e.getClass().getSimpleName());
        }
        return item;
    }

    private Map<String, Object> buildMapBatch(AdminMapper mapper, MapTableSpec spec) {
        Map<String, Object> item = baseBatchRow("지도 · 주변시설", spec.tableName, spec.label, spec.source, false);
        if (!isAccessible(mapper, spec.tableName)) {
            item.put("status", "UNAVAILABLE");
            item.put("note", "표 없음 또는 조회 권한 없음");
            return item;
        }
        try {
            Map<String, Object> stats = mapper.selectMapTableBatchStats(spec.kind);
            long rows = num(stats.get("row_count"));
            item.put("row_count", rows);
            item.put("last_updated_at", strOrNull(stats.get("last_updated_at")));
            item.put("status", rows > 0 ? "OK" : "EMPTY");
            item.put("note", rows > 0 ? "정상 적재" : "자료 0건 (수집 대기)");
        } catch (Exception e) {
            log.warn("배치 조회 실패 {}: {}", spec.tableName, e.getClass().getSimpleName());
            item.put("status", "ERROR");
            item.put("note", "조회 실패: " + e.getClass().getSimpleName());
        }
        return item;
    }

    private Map<String, Object> buildQfieldBatch(AdminMapper mapper) {
        String tableName = "qfield.facility_total_view";
        Map<String, Object> item = baseBatchRow("현장 시설물", tableName, "현장조사 통합 뷰", "sj-qfieldsync (30초)", false);
        if (!isAccessible(mapper, tableName)) {
            item.put("status", "UNAVAILABLE");
            item.put("note", "현재 DB 계정에 qfield 조회 권한 없음");
            return item;
        }
        try {
            Long cnt = mapper.selectQfieldFacilityCount();
            long rows = cnt == null ? 0L : cnt;
            item.put("row_count", rows);
            item.put("last_updated_at", null);
            item.put("status", rows > 0 ? "OK" : "EMPTY");
            item.put("note", rows > 0 ? "동기화 정상" : "자료 0건");
        } catch (Exception e) {
            log.warn("배치 조회 실패 {}: {}", tableName, e.getClass().getSimpleName());
            item.put("status", "ERROR");
            item.put("note", "조회 실패: " + e.getClass().getSimpleName());
        }
        return item;
    }

    private Map<String, Object> baseBatchRow(
            String domain, String tableName, String label, String source, boolean estimated) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("domain", domain);
        row.put("table_name", tableName);
        row.put("label", label);
        row.put("source", source);
        row.put("estimated", estimated);
        row.put("row_count", 0L);
        row.put("last_updated_at", null);
        row.put("status", "UNAVAILABLE");
        row.put("note", "");
        return row;
    }

    private boolean isAccessible(AdminMapper mapper, String tableName) {
        try {
            return Boolean.TRUE.equals(mapper.selectTableAccessible(tableName));
        } catch (Exception e) {
            return false;
        }
    }

    private Map<String, Object> notConfiguredSection(String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", false);
        result.put("reason", "NOT_CONFIGURED");
        result.put("message", message);
        result.put("checked_at", KST_FMT.format(Instant.now()));
        result.put("summary", Map.of());
        return result;
    }

    private List<Map<String, Object>> safeList(java.util.function.Supplier<List<Map<String, Object>>> supplier) {
        try {
            List<Map<String, Object>> list = supplier.get();
            return list == null ? List.of() : list;
        } catch (Exception e) {
            log.warn("목록 조회 건너뜀: {}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    private Map<String, Object> safeMap(java.util.function.Supplier<Map<String, Object>> supplier) {
        try {
            Map<String, Object> map = supplier.get();
            return map == null ? Map.of() : map;
        } catch (Exception e) {
            log.warn("요약 조회 건너뜀: {}", e.getClass().getSimpleName());
            return Map.of();
        }
    }

    private UserActivity getOrCreateUser(Map<String, UserActivity> map, String username) {
        String key = username.isEmpty() ? "(알 수 없음)" : username;
        return map.computeIfAbsent(key, UserActivity::new);
    }

    private static long num(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        return 0L;
    }

    private static String str(Object value) {
        return value == null ? "" : value.toString();
    }

    private static String strOrNull(Object value) {
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static final class MapTableSpec {
        private final String kind;
        private final String tableName;
        private final String label;
        private final String source;

        private MapTableSpec(String kind, String tableName, String label, String source) {
            this.kind = kind;
            this.tableName = tableName;
            this.label = label;
            this.source = source;
        }
    }

    private static final class UserActivity {
        private final String username;
        private long favoriteCount;
        private long recentCount;
        private long noteCount;
        private long reviewCount;
        private long planCount;
        private long fileCount;
        private long listingCount;
        private boolean kakaoLinked;
        private boolean kakaoEnabled;
        private String lastActivityAt;

        private UserActivity(String username) {
            this.username = username;
        }

        private void touch(String timestamp) {
            if (timestamp == null || timestamp.isEmpty()) {
                return;
            }
            if (lastActivityAt == null || timestamp.compareTo(lastActivityAt) > 0) {
                lastActivityAt = timestamp;
            }
        }

        private Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("username", username);
            map.put("favorite_count", favoriteCount);
            map.put("review_count", reviewCount);
            map.put("plan_count", planCount);
            map.put("review_file_count", fileCount);
            map.put("review_listing_count", listingCount);
            map.put("note_count", noteCount);
            map.put("recent_count", recentCount);
            map.put("kakao_linked", kakaoLinked);
            map.put("kakao_enabled", kakaoEnabled);
            map.put("last_activity_at", lastActivityAt);
            return map;
        }
    }
}
