package com.sjlab.admin.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 시설물 보수 처리 현황(2026-12-23 사용자 요청: 관리자 후보 7번).
 *
 * <p>현장조사 앱에서 "보수 필요"(repair_required_yn='Y')로 올라온 시설물이 내업에서 어디까지 처리됐는지 본다.
 * 원천은 둘이다.
 * <ul>
 *   <li>{@code qfield.facility_total_view}: 현장조사 시설물 통합 뷰. sj-qfieldsync 가 프로젝트 표가 바뀔 때마다
 *       DROP 후 다시 만든다. 그래서 권한은 뷰 하나가 아니라 스키마 기본 권한으로 줘야 한다
 *       ({@code sj-lab/db/admin/admin_grant_facility_read.sql}).</li>
 *   <li>{@code map.facility_office_work}: 내업 기록. 시설물마다 가장 최근 기록(use_yn='y', work_id 최대)의 상태를 쓰고,
 *       기록이 없으면 미완료(PENDING, 화면은 지도 사이트와 같은 이름)다. 지도 서비스(mapservice-rest)의 시설물 목록과 같은 규칙이다.</li>
 * </ul>
 * 담당자 이름 · 전화 · 메일 칸(manager_*, pic_*)은 읽지 않는다. 시설명 · 주소는 지도 사이트에서 로그인한 누구나
 * 보는 값이라 그대로 둔다.
 *
 * <p>보수 필요 시설물만 읍면동(public.g_emd)과 공간으로 맞춘다. 경계 도형이 커서 DB 가 바쁠 때 몇 초가 걸리므로
 * 5분 담아 두고 10분마다 뒤에서 다시 읽는다({@link AdminWarmup}).
 */
@Service
public class FacilityRepairService {

    private static final Logger log = LoggerFactory.getLogger(FacilityRepairService.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter KST_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(KST);

    static final String VIEW = "qfield.facility_total_view";
    static final String WORK = "map.facility_office_work";
    static final String GRANT_SCRIPT = "sj-lab/db/admin/admin_grant_facility_read.sql";
    /**
     * 읍면동 경계를 맞추는 질의가 DB 가 식어 있으면 30초를 넘긴다(2026-12-23 실측: 처음 두 번 30초 초과로 실패,
     * 그다음부터 1초). 사람이 기다리는 일은 드물고(뒤에서 10분마다 채운다) 실패하면 5분 동안 빈 화면이라 넉넉히 둔다.
     */
    static final int QUERY_TIMEOUT_SEC = 90;
    static final int LIST_LIMIT = 2000;
    /** 접수도 안 된 채 이만큼 지나면 경고한다. */
    static final int PENDING_WARN_DAYS = 14;
    static final int MONTHS = 12;
    static final List<String> STATUS_ORDER = List.of("PENDING", "RECEIVED", "IN_PROGRESS", "HOLD", "DONE");

    private static final String COUNTS_SQL = """
            select count(*) as total,
                   count(*) filter (where repair_required_yn = 'Y') as repair,
                   to_char(max(inspected_at), 'YYYY-MM-DD HH24:MI:SS') as last_inspected_at
              from qfield.facility_total_view
             where use_yn = 'y'
            """;

    /** 최신 내업 기록을 붙이는 판. 내업 표를 못 읽으면 아래 판을 쓴다. */
    private static final String LIST_SQL = """
            select f.total_id, f.fclt_nm, f.inst_nm, f.daddr, f.facility_condition,
                   to_char(coalesce(f.inspected_at, f.reg_date), 'YYYY-MM-DD') as inspected_date,
                   e.emd_cd, e.emd_nm, s.sgg_nm, si.sido_nm,
                   coalesce(w.work_status, 'PENDING') as work_status,
                   w.work_id,
                   to_char(w.plan_date, 'YYYY-MM-DD') as plan_date,
                   to_char(w.complete_date, 'YYYY-MM-DD') as complete_date,
                   w.dept_nm, w.vendor_nm, w.cost,
                   to_char(w.update_at, 'YYYY-MM-DD HH24:MI') as work_updated_at
              from qfield.facility_total_view f
              left join lateral (
                    select g.emd_cd, g.emd_nm from public.g_emd g
                     where ST_Intersects(g.geom, ST_Transform(f.geom, 4326)) limit 1) e on true
              left join public.g_sgg s on s.sgg_cd = substring(e.emd_cd, 1, 5)
              left join public.g_sido si on si.sido_cd = substring(e.emd_cd, 1, 2)
              left join lateral (
                    select w.work_id, w.work_status, w.plan_date, w.complete_date, w.dept_nm, w.vendor_nm, w.cost, w.update_at
                      from map.facility_office_work w
                     where w.total_id = f.total_id and w.use_yn = 'y'
                     order by w.work_id desc limit 1) w on true
             where f.use_yn = 'y' and f.repair_required_yn = 'Y'
             order by coalesce(f.inspected_at, f.reg_date)
             limit ?
            """;

    private static final String LIST_NO_WORK_SQL = """
            select f.total_id, f.fclt_nm, f.inst_nm, f.daddr, f.facility_condition,
                   to_char(coalesce(f.inspected_at, f.reg_date), 'YYYY-MM-DD') as inspected_date,
                   e.emd_cd, e.emd_nm, s.sgg_nm, si.sido_nm,
                   'PENDING' as work_status
              from qfield.facility_total_view f
              left join lateral (
                    select g.emd_cd, g.emd_nm from public.g_emd g
                     where ST_Intersects(g.geom, ST_Transform(f.geom, 4326)) limit 1) e on true
              left join public.g_sgg s on s.sgg_cd = substring(e.emd_cd, 1, 5)
              left join public.g_sido si on si.sido_cd = substring(e.emd_cd, 1, 2)
             where f.use_yn = 'y' and f.repair_required_yn = 'Y'
             order by coalesce(f.inspected_at, f.reg_date)
             limit ?
            """;

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final Executor refreshExecutor;
    private final StaleCache<Map<String, Object>> cache = new StaleCache<>("시설물 보수", 5 * 60_000L, 60 * 60_000L);
    /** 다시 읽기가 실패해도 잘 읽은 값을 지우지 않으려고 따로 들고 있는다(저장 칸은 실패 결과도 그대로 담는다). */
    private volatile Map<String, Object> lastGood;

    public FacilityRepairService(
            ObjectProvider<DataSource> dataSourceProvider,
            @Qualifier("adminRefreshExecutor") Executor refreshExecutor) {
        this.dataSourceProvider = dataSourceProvider;
        this.refreshExecutor = refreshExecutor;
    }

    public Map<String, Object> getStatus(boolean refresh) {
        if (dataSourceProvider.getIfAvailable() == null) {
            return load();
        }
        return cache.get(refresh, this::load, refreshExecutor);
    }

    /** 기동 직후와 10분마다 뒤에서 미리 읽어 둔다. */
    public void warm() {
        if (dataSourceProvider.getIfAvailable() != null) {
            cache.warm(this::load, refreshExecutor);
        }
    }

    private Map<String, Object> load() {
        String checkedAt = KST_FMT.format(Instant.now());
        DataSource ds = dataSourceProvider.getIfAvailable();
        if (ds == null) {
            return notReady(checkedAt, "NOT_CONFIGURED", "DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
        }
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.setQueryTimeout(QUERY_TIMEOUT_SEC);
        try {
            if (!canRead(jdbc, VIEW)) {
                Map<String, Object> r = notReady(checkedAt, "NO_PRIVILEGE",
                        "관리자 서버 계정이 현장조사 시설물 뷰(" + VIEW + ")를 읽을 권한이 없습니다. DB 담당자가 권한 스크립트를 실행하면 10분 안에 켜집니다.");
                r.put("grant_script", GRANT_SCRIPT);
                return r;
            }
            boolean workReady = canRead(jdbc, WORK);
            Map<String, Object> counts = jdbc.queryForMap(COUNTS_SQL);
            List<Map<String, Object>> rows = workReady
                    ? jdbc.queryForList(LIST_SQL, LIST_LIMIT)
                    : jdbc.queryForList(LIST_NO_WORK_SQL, LIST_LIMIT);
            Map<String, Object> result = summarize(rows, counts, workReady, LocalDate.now(KST));
            result.put("checked_at", checkedAt);
            if (!workReady) {
                result.put("grant_script", GRANT_SCRIPT);
            }
            lastGood = result;
            return result;
        } catch (Exception e) {
            log.warn("시설물 보수 현황 조회 실패: {}", e.getClass().getSimpleName() + ": " + firstLine(e.getMessage()));
            Map<String, Object> good = lastGood;
            if (good != null) {
                return keepLastGood(good, checkedAt);
            }
            return notReady(checkedAt, "QUERY_FAILED", "현장조사 시설물을 읽지 못했습니다. DB 가 느리거나 응답하지 않을 수 있습니다.");
        }
    }

    /** 마지막으로 잘 읽은 값을 그대로 주고, 방금 다시 읽기가 실패했다는 경고를 맨 앞에 붙인다. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> keepLastGood(Map<String, Object> good, String failedAt) {
        Map<String, Object> r = new LinkedHashMap<>(good);
        List<Map<String, Object>> alerts = new ArrayList<>();
        alerts.add(alert("warn", "방금(" + failedAt + ") 다시 읽기가 실패해 " + good.get("checked_at")
                + " 에 읽은 값을 보여 줍니다. DB 가 느리면 생깁니다."));
        Object old = good.get("alerts");
        if (old instanceof List<?> list) {
            alerts.addAll((List<Map<String, Object>>) list);
        }
        r.put("alerts", alerts);
        r.put("stale", true);
        return r;
    }

    private static boolean canRead(JdbcTemplate jdbc, String table) {
        // 스키마 USAGE 가 없으면 to_regclass 자체가 "permission denied for schema" 오류를 낸다(2026-12-23 qfield 에서 확인).
        // 그래서 스키마 → 표 있음 → 표 권한 순서로 본다. 없는 표에 바로 has_table_privilege 를 불러도 오류다.
        String schema = table.substring(0, table.indexOf('.'));
        Boolean ok = jdbc.queryForObject(
                "select case when not exists (select 1 from pg_namespace where nspname = ?) then false"
                        + " when not has_schema_privilege(current_user, ?, 'USAGE') then false"
                        + " when to_regclass(?) is null then false"
                        + " else has_table_privilege(current_user, ?, 'SELECT') end",
                Boolean.class, schema, schema, table, table);
        return Boolean.TRUE.equals(ok);
    }

    private static Map<String, Object> notReady(String checkedAt, String reason, String message) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("checked_at", checkedAt);
        r.put("ready", false);
        r.put("reason", reason);
        r.put("message", message);
        return r;
    }

    /** 줄 목록으로 숫자 · 상태별 · 지역별 · 월별 · 목록 · 경고를 만든다. DB 없이 시험할 수 있게 따로 둔다. */
    static Map<String, Object> summarize(List<Map<String, Object>> rows, Map<String, Object> counts,
                                         boolean workReady, LocalDate today) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", true);
        result.put("work_ready", workReady);

        Map<String, Integer> byStatus = new LinkedHashMap<>();
        STATUS_ORDER.forEach(s -> byStatus.put(s, 0));
        Map<String, Integer> byCondition = new LinkedHashMap<>();
        Map<String, int[]> byRegion = new LinkedHashMap<>();
        List<Map<String, Object>> items = new ArrayList<>();
        int open = 0;
        int overdue = 0;
        int stalePending = 0;
        int oldestPendingDays = -1;
        long doneDaysSum = 0;
        int doneDaysN = 0;
        double doneCost = 0;
        int doneCostN = 0;

        Map<YearMonth, int[]> monthly = new LinkedHashMap<>();
        YearMonth thisMonth = YearMonth.from(today);
        for (int i = MONTHS - 1; i >= 0; i--) {
            monthly.put(thisMonth.minusMonths(i), new int[2]);
        }

        for (Map<String, Object> row : rows) {
            String status = str(row.get("work_status"));
            if (status == null || !byStatus.containsKey(status)) {
                status = "PENDING";
            }
            byStatus.merge(status, 1, Integer::sum);
            String cond = str(row.get("facility_condition"));
            byCondition.merge(cond == null ? "UNKNOWN" : cond, 1, Integer::sum);

            LocalDate inspected = date(row.get("inspected_date"));
            LocalDate planned = date(row.get("plan_date"));
            LocalDate completed = date(row.get("complete_date"));
            boolean done = "DONE".equals(status);

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("total_id", row.get("total_id"));
            item.put("fclt_nm", row.get("fclt_nm"));
            item.put("inst_nm", row.get("inst_nm"));
            item.put("daddr", row.get("daddr"));
            item.put("facility_condition", cond);
            item.put("region", region(row));
            item.put("inspected_date", row.get("inspected_date"));
            item.put("work_status", status);
            item.put("plan_date", row.get("plan_date"));
            item.put("complete_date", row.get("complete_date"));
            item.put("dept_nm", row.get("dept_nm"));
            item.put("vendor_nm", row.get("vendor_nm"));
            item.put("cost", row.get("cost") instanceof Number n ? n.longValue() : null);
            item.put("work_updated_at", row.get("work_updated_at"));

            if (done) {
                if (inspected != null && completed != null) {
                    long d = Math.max(0, ChronoUnit.DAYS.between(inspected, completed));
                    item.put("days_to_done", d);
                    doneDaysSum += d;
                    doneDaysN++;
                }
                if (row.get("cost") instanceof Number n) {
                    doneCost += n.doubleValue();
                    doneCostN++;
                }
            } else {
                open++;
                if (inspected != null) {
                    long d = Math.max(0, ChronoUnit.DAYS.between(inspected, today));
                    item.put("days_open", d);
                    if ("PENDING".equals(status)) {
                        oldestPendingDays = (int) Math.max(oldestPendingDays, d);
                        if (d >= PENDING_WARN_DAYS) {
                            stalePending++;
                        }
                    }
                }
                if (planned != null && planned.isBefore(today)) {
                    item.put("overdue", true);
                    item.put("overdue_days", ChronoUnit.DAYS.between(planned, today));
                    overdue++;
                }
            }
            items.add(item);

            String regionKey = regionKey(row);
            int[] reg = byRegion.computeIfAbsent(regionKey, k -> new int[2]);
            reg[0]++;
            if (done) {
                reg[1]++;
            }

            if (inspected != null && monthly.containsKey(YearMonth.from(inspected))) {
                monthly.get(YearMonth.from(inspected))[0]++;
            }
            if (done && completed != null && monthly.containsKey(YearMonth.from(completed))) {
                monthly.get(YearMonth.from(completed))[1]++;
            }
        }

        int repair = rows.size();
        int doneCount = byStatus.get("DONE");
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total_facilities", num(counts.get("total")));
        summary.put("repair_required", num(counts.get("repair")));
        summary.put("listed", repair);
        summary.put("truncated", num(counts.get("repair")) != null && num(counts.get("repair")) > repair);
        summary.put("open", open);
        summary.put("done", doneCount);
        summary.put("done_pct", repair == 0 ? null : Math.round(doneCount * 1000.0 / repair) / 10.0);
        summary.put("overdue", overdue);
        summary.put("stale_pending", stalePending);
        summary.put("oldest_pending_days", oldestPendingDays < 0 ? null : oldestPendingDays);
        summary.put("avg_days_to_done", doneDaysN == 0 ? null : Math.round(doneDaysSum * 10.0 / doneDaysN) / 10.0);
        summary.put("done_cost_total", doneCostN == 0 ? null : Math.round(doneCost));
        summary.put("last_inspected_at", counts.get("last_inspected_at"));
        result.put("summary", summary);

        List<Map<String, Object>> statusList = new ArrayList<>();
        byStatus.forEach((k, v) -> statusList.add(Map.of("status", k, "count", v)));
        result.put("by_status", statusList);

        List<Map<String, Object>> condList = new ArrayList<>();
        byCondition.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> condList.add(Map.of("condition", e.getKey(), "count", e.getValue())));
        result.put("by_condition", condList);

        List<Map<String, Object>> regionList = new ArrayList<>();
        byRegion.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0]))
                .forEach(e -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("region", e.getKey());
                    m.put("count", e.getValue()[0]);
                    m.put("done", e.getValue()[1]);
                    m.put("open", e.getValue()[0] - e.getValue()[1]);
                    regionList.add(m);
                });
        result.put("by_region", regionList);

        List<Map<String, Object>> monthList = new ArrayList<>();
        monthly.forEach((ym, v) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("month", ym.toString());
            m.put("requested", v[0]);
            m.put("done", v[1]);
            monthList.add(m);
        });
        result.put("monthly", monthList);

        // 처리할 것부터: 기한 넘김 → 미완료(기록 없음) 오래된 순 → 나머지 미완료 → 완료(최근 완료 순)
        items.sort(Comparator
                .comparing((Map<String, Object> m) -> "DONE".equals(m.get("work_status")))
                .thenComparing(m -> !Boolean.TRUE.equals(m.get("overdue")))
                .thenComparing(m -> -longOr(m.get("days_open"), -1))
                .thenComparing(m -> String.valueOf(m.get("complete_date")), Comparator.reverseOrder()));
        result.put("items", items);

        List<Map<String, Object>> alerts = new ArrayList<>();
        if (!workReady) {
            alerts.add(alert("warn", "내업 기록 표(" + WORK + ")를 읽을 권한이 없어 처리 상태를 모두 미완료로 보여 줍니다."));
        }
        if (overdue > 0) {
            alerts.add(alert("danger", "계획일을 넘긴 보수 " + overdue + "건이 아직 끝나지 않았습니다."));
        }
        if (stalePending > 0) {
            alerts.add(alert("warn", "내업 기록 없이 " + PENDING_WARN_DAYS + "일 넘게 기다린 보수 요청이 " + stalePending
                    + "건입니다(가장 오래된 것 " + oldestPendingDays + "일째)."));
        }
        int hold = byStatus.get("HOLD");
        if (hold > 0) {
            alerts.add(alert("warn", "보류 중인 보수가 " + hold + "건 있습니다."));
        }
        if (Boolean.TRUE.equals(summary.get("truncated"))) {
            alerts.add(alert("warn", "보수 필요 시설물이 " + LIST_LIMIT + "건을 넘어 오래된 것부터 " + LIST_LIMIT + "건만 셌습니다."));
        }
        result.put("alerts", alerts);
        return result;
    }

    private static String region(Map<String, Object> row) {
        StringBuilder sb = new StringBuilder();
        String prev = null;
        for (String k : List.of("sido_nm", "sgg_nm", "emd_nm")) {
            String v = str(row.get(k));
            // 세종처럼 시도와 시군구 이름이 같으면 한 번만 적는다.
            if (v != null && !v.equals(prev)) {
                prev = v;
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(v);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 지역별 묶음은 시군구 단위. 경계 밖(바다 · 좌표 없음)은 "지역 확인 불가". */
    private static String regionKey(Map<String, Object> row) {
        String sido = str(row.get("sido_nm"));
        String sgg = str(row.get("sgg_nm"));
        if (sgg == null) {
            return "지역 확인 불가";
        }
        return sido == null || sido.equals(sgg) ? sgg : sido + " " + sgg;
    }

    private static Map<String, Object> alert(String level, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("message", message);
        return m;
    }

    private static String str(Object v) {
        if (v == null) {
            return null;
        }
        String s = v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static LocalDate date(Object v) {
        String s = str(v);
        if (s == null || s.length() < 10) {
            return null;
        }
        try {
            return LocalDate.parse(s.substring(0, 10));
        } catch (Exception e) {
            return null;
        }
    }

    private static Long num(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    private static long longOr(Object v, long fallback) {
        return v instanceof Number n ? n.longValue() : fallback;
    }

    private static String firstLine(String m) {
        return m == null ? "" : m.lines().findFirst().orElse("");
    }
}
