package com.sjlab.admin.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 실거래 수집 달력(2026-12-23 사용자 요청: 관리자 후보 5번).
 *
 * <p>국토교통부 실거래를 모아 둔 {@code estate} 표 여덟 개(아파트 · 오피스텔 · 연립다세대 · 단독다가구 × 매매 · 전월세)를
 * 거래 연월마다 세어, 빠진 달 · 유난히 적게 들어온 달 · 최근 자료가 멈춘 종류를 찾는다.
 *
 * <p>합계 4천만 건이라 화면을 열 때 세지 않는다.
 * <ul>
 *   <li>표마다 {@code (deal_year, deal_month)} 인덱스만 읽는다(표 본문을 읽지 않는다).</li>
 *   <li>전 기간은 일주일에 한 번(과 서버가 뜬 직후), 최근 두 해(올해 · 작년)는 3시간마다 다시 센다. 2년보다 지난 달 숫자는
 *       백필 때만 바뀌고, 실거래 수집은 하루 몇 번 도는 배치라 그보다 자주 셀 까닭이 없다(2026-12-23 사용자 결정:
 *       처음 하루 한 번 · 30분마다로 만들었다가 운영 DB 부담을 줄이려고 늘렸다).</li>
 *   <li>DB 가 느리면 한 표에 몇 분이 걸린다(2026-12-23 실측: 아파트 전월세 두 해 치 46MB 를 읽는 데 132초).
 *       그래서 다른 탭이 함께 쓰는 일꾼(adminRefreshExecutor)을 쓰지 않고 이 서비스만의 일꾼 하나에서 돌린다.</li>
 *   <li>화면은 기다리지 않는다. 늘 마지막으로 센 값을 주고, 아직 못 센 표는 {@code COUNTING} 으로 알린다.</li>
 *   <li>표마다 따로 센다. 한 표가 실패해도 나머지는 보인다.</li>
 * </ul>
 * 표 이름은 아래 목록에 박아 두고 질의에 글자로 끼워 넣는다. 사용자 입력은 들어가지 않는다.
 */
@Service
public class EstateCalendarService {

    private static final Logger log = LoggerFactory.getLogger(EstateCalendarService.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter KST_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(KST);

    /**
     * 표 하나 전 기간을 세는 한도. 인덱스만 읽어도 방문 표시(visibility map)가 늦은 줄은 표 본문을 되짚어
     * DB 가 느릴 때 아파트 매매 한 표에 4분을 넘겼다(2026-12-23 실측). 일주일에 한 번 이 서비스만의 일꾼에서 돌아 넉넉히 둔다.
     */
    static final int FULL_TIMEOUT_SEC = 1800;
    static final int RECENT_TIMEOUT_SEC = 300;
    static final long FULL_EVERY_MS = 7 * 24 * 60 * 60_000L;
    /** 실거래 신고 기한이 계약 뒤 30일이라 이번 달 · 지난달은 아직 들어오는 중이다. 빠짐 · 적음 판단에서 뺀다. */
    static final int OPEN_MONTHS = 2;
    /** 앞뒤 6달(자기 빼고) 가운데값의 이 비율 아래면 "적게 들어온 달". 2022년처럼 시장이 천천히 식은 해는 이웃도 같이 낮아 걸리지 않는다. */
    static final double LOW_RATIO = 0.25;
    static final int NEIGHBOR = 6;
    /** 마지막 자료가 이 달수보다 오래됐으면(열린 두 달 빼고) 수집이 멈춘 것으로 본다. */
    static final int STALE_MONTHS = 1;

    record Spec(String key, String table, String type, String deal) {
        String label() {
            return type + " " + deal;
        }
    }

    static final List<Spec> SPECS = List.of(
            new Spec("apt_trade", "estate.apt_trade", "아파트", "매매"),
            new Spec("apt_rent", "estate.apt_rent", "아파트", "전월세"),
            new Spec("offi_trade", "estate.offi_trade", "오피스텔", "매매"),
            new Spec("offi_rent", "estate.offi_rent", "오피스텔", "전월세"),
            new Spec("rh_trade", "estate.rh_trade", "연립다세대", "매매"),
            new Spec("rh_rent", "estate.rh_rent", "연립다세대", "전월세"),
            new Spec("sh_trade", "estate.sh_trade", "단독다가구", "매매"),
            new Spec("sh_rent", "estate.sh_rent", "단독다가구", "전월세"));

    /**
     * 세는 순서. 화면 순서(SPECS)와 달리 작은 표부터 센다. 전 기간이 40분 걸려(2026-12-23 실측: 아파트 매매 8.6분 ·
     * 아파트 전월세 15분 넘음 · 나머지 여섯 합쳐 16분) 큰 표부터 세면 배포 뒤 24분 동안 화면이 거의 비어 있다.
     */
    static final List<String> COUNT_ORDER = List.of(
            "offi_trade", "offi_rent", "sh_trade", "rh_rent", "sh_rent", "rh_trade", "apt_trade", "apt_rent");

    /** 표 하나의 센 결과. 바꿀 때는 통째로 새로 넣는다(읽는 쪽이 반쯤 바뀐 값을 보지 않게). */
    record Counted(Map<YearMonth, Long> counts, String fullAt, String recentAt, long fullMs, String error, String reason) {
    }

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "estate-calendar");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, Counted> state = new ConcurrentHashMap<>();
    private volatile long lastFullStartedAt;
    private volatile String runningNote;

    /**
     * 저절로 셀지. 로컬은 끈다(application-local.yml) — 개발 DB 가 운영 DB 와 같은 인스턴스라, 로컬 서버를 띄울 때마다
     * 운영 DB 에서 40분짜리 세기가 한 번 더 돈다. 꺼 두면 관리자가 "다시 세기" 를 누를 때만 센다.
     */
    private final boolean autoCount;

    public EstateCalendarService(
            ObjectProvider<DataSource> dataSourceProvider,
            @Value("${admin.estate-calendar.auto:true}") boolean autoCount) {
        this.dataSourceProvider = dataSourceProvider;
        this.autoCount = autoCount;
    }

    /** 일정이 부른다. 저절로 세기를 꺼 두었으면 아무것도 하지 않는다. */
    public void scheduledRefresh() {
        if (autoCount) {
            refreshAsync(false);
        }
    }

    @PreDestroy
    void stop() {
        worker.shutdownNow();
    }

    /**
     * 뒤에서 다시 센다. 전 기간을 센 지 하루가 넘었으면(또는 처음이면) 전 기간, 아니면 최근 두 해만.
     * 이미 세고 있으면 아무것도 하지 않는다. {@code forceRecent} 는 관리자의 "지금 다시 세기" 다.
     */
    public boolean refreshAsync(boolean forceRecent) {
        if (dataSourceProvider.getIfAvailable() == null || !running.compareAndSet(false, true)) {
            return false;
        }
        boolean full = !forceRecent && System.currentTimeMillis() - lastFullStartedAt >= FULL_EVERY_MS;
        try {
            worker.execute(() -> {
                try {
                    if (full) {
                        lastFullStartedAt = System.currentTimeMillis();
                    }
                    countAll(full);
                } catch (Exception e) {
                    log.warn("실거래 달력 세기 실패: {}", e.getClass().getSimpleName());
                } finally {
                    runningNote = null;
                    running.set(false);
                }
            });
            return true;
        } catch (Exception e) {
            running.set(false);
            return false;
        }
    }

    private void countAll(boolean full) {
        DataSource ds = dataSourceProvider.getIfAvailable();
        if (ds == null) {
            return;
        }
        long started = System.currentTimeMillis();
        int fromYear = LocalDate.now(KST).getYear() - 1;
        for (String key : COUNT_ORDER) {
            Spec spec = SPECS.stream().filter(x -> x.key().equals(key)).findFirst().orElseThrow();
            Counted prev = state.get(spec.key());
            // 전 기간을 한 번도 못 센 표는 최근만 세면 반쪽 달력이 되므로 전 기간으로 센다.
            boolean fullThis = full || prev == null || prev.fullAt() == null;
            runningNote = spec.label() + (fullThis ? " (전 기간)" : " (최근 두 해)");
            state.put(spec.key(), countOne(ds, spec, prev, fullThis, fromYear));
        }
        log.info("실거래 달력 {} 세기 {}ms", full ? "전 기간" : "최근", System.currentTimeMillis() - started);
    }

    private Counted countOne(DataSource ds, Spec spec, Counted prev, boolean full, int fromYear) {
        String now = KST_FMT.format(Instant.now());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.setQueryTimeout(full ? FULL_TIMEOUT_SEC : RECENT_TIMEOUT_SEC);
        long t = System.currentTimeMillis();
        try {
            if (!canRead(jdbc, spec.table())) {
                return new Counted(Map.of(), null, null, 0, "표가 없거나 읽을 권한이 없습니다.", "NO_TABLE");
            }
            String sql = "select deal_year, deal_month, count(*) as n from " + spec.table()
                    + (full ? "" : " where deal_year >= ?") + " group by deal_year, deal_month";
            List<Map<String, Object>> rows = full ? jdbc.queryForList(sql) : jdbc.queryForList(sql, fromYear);
            Map<YearMonth, Long> counts = new TreeMap<>();
            if (!full && prev != null) {
                // 최근 두 해만 새 값으로 바꾸고 그 앞은 전 기간 때 센 값을 그대로 둔다.
                prev.counts().forEach((ym, n) -> {
                    if (ym.getYear() < fromYear) {
                        counts.put(ym, n);
                    }
                });
            }
            for (Map<String, Object> r : rows) {
                Object y = r.get("deal_year");
                Object m = r.get("deal_month");
                if (y instanceof Number yn && m instanceof Number mn && mn.intValue() >= 1 && mn.intValue() <= 12) {
                    counts.put(YearMonth.of(yn.intValue(), mn.intValue()), ((Number) r.get("n")).longValue());
                }
            }
            long took = System.currentTimeMillis() - t;
            return new Counted(counts, full ? now : prev.fullAt(), now, full ? took : prev.fullMs(), null, null);
        } catch (Exception e) {
            log.warn("실거래 달력 {} 세기 실패: {}", spec.table(), e.getClass().getSimpleName());
            String msg = "세지 못했습니다(" + e.getClass().getSimpleName() + "). DB 가 느리면 생깁니다. 3시간 뒤 다시 셉니다.";
            // 전에 센 값이 있으면 지우지 않는다.
            if (prev != null && prev.fullAt() != null) {
                return new Counted(prev.counts(), prev.fullAt(), prev.recentAt(), prev.fullMs(), msg, "STALE");
            }
            return new Counted(Map.of(), null, null, 0, msg, "FAILED");
        }
    }

    private static boolean canRead(JdbcTemplate jdbc, String table) {
        String schema = table.substring(0, table.indexOf('.'));
        Boolean ok = jdbc.queryForObject(
                "select case when not exists (select 1 from pg_namespace where nspname = ?) then false"
                        + " when not has_schema_privilege(current_user, ?, 'USAGE') then false"
                        + " when to_regclass(?) is null then false"
                        + " else has_table_privilege(current_user, ?, 'SELECT') end",
                Boolean.class, schema, schema, table, table);
        return Boolean.TRUE.equals(ok);
    }

    /** 화면용. 기다리지 않고 마지막으로 센 값을 준다. 관리자가 새로 고침하면 최근 두 해를 뒤에서 다시 센다. */
    public Map<String, Object> getCalendar(boolean refresh) {
        String checkedAt = KST_FMT.format(Instant.now());
        if (dataSourceProvider.getIfAvailable() == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("checked_at", checkedAt);
            r.put("ready", false);
            r.put("reason", "NOT_CONFIGURED");
            r.put("message", "DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
            return r;
        }
        if (refresh) {
            refreshAsync(true);
        } else if (state.isEmpty() && autoCount) {
            refreshAsync(false);
        }
        Map<String, Object> r = summarize(state, YearMonth.now(KST));
        r.put("checked_at", checkedAt);
        r.put("counting", running.get());
        r.put("counting_note", runningNote);
        r.put("auto_count", autoCount);
        return r;
    }

    // ------------------------------------------------------------------------------------------------------------
    // 집계 (DB 없이 시험한다)
    // ------------------------------------------------------------------------------------------------------------

    static Map<String, Object> summarize(Map<String, Counted> state, YearMonth current) {
        YearMonth openFrom = current.minusMonths(OPEN_MONTHS - 1L);
        List<Map<String, Object>> tables = new ArrayList<>();
        List<Map<String, Object>> alerts = new ArrayList<>();
        YearMonth globalFirst = null;
        long totalRows = 0;
        int okTables = 0;
        int missingTotal = 0;
        int lowTotal = 0;
        int staleTables = 0;

        for (Spec spec : SPECS) {
            Counted c = state.get(spec.key());
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("key", spec.key());
            t.put("type", spec.type());
            t.put("deal", spec.deal());
            t.put("label", spec.label());
            if (c == null) {
                t.put("status", "COUNTING");
                tables.add(t);
                continue;
            }
            t.put("counted_full_at", c.fullAt());
            t.put("counted_recent_at", c.recentAt());
            t.put("full_ms", c.fullMs());
            if (c.reason() != null && !"STALE".equals(c.reason())) {
                t.put("status", c.reason());
                t.put("message", c.error());
                if ("FAILED".equals(c.reason())) {
                    alerts.add(alert("warn", spec.label() + " 자료를 " + c.error()));
                }
                tables.add(t);
                continue;
            }
            if (c.error() != null) {
                alerts.add(alert("warn", spec.label() + ": 방금 다시 세기가 실패해 " + c.recentAt() + " 에 센 값을 보여 줍니다."));
            }
            Map<YearMonth, Long> counts = c.counts();
            if (counts.isEmpty()) {
                t.put("status", "EMPTY");
                t.put("total", 0L);
                alerts.add(alert("warn", spec.label() + " 자료가 한 건도 없습니다."));
                tables.add(t);
                continue;
            }
            YearMonth first = counts.keySet().stream().min(YearMonth::compareTo).orElseThrow();
            YearMonth last = counts.entrySet().stream().filter(e -> e.getValue() > 0)
                    .map(Map.Entry::getKey).max(YearMonth::compareTo).orElse(first);
            if (globalFirst == null || first.isBefore(globalFirst)) {
                globalFirst = first;
            }

            List<YearMonth> span = new ArrayList<>();
            for (YearMonth ym = first; !ym.isAfter(current); ym = ym.plusMonths(1)) {
                span.add(ym);
            }
            long total = 0;
            long maxMonth = 0;
            List<String> missing = new ArrayList<>();
            List<String> low = new ArrayList<>();
            List<Map<String, Object>> months = new ArrayList<>();
            for (int i = 0; i < span.size(); i++) {
                YearMonth ym = span.get(i);
                long n = counts.getOrDefault(ym, 0L);
                total += n;
                maxMonth = Math.max(maxMonth, n);
                String flag;
                Long median = null;
                if (!ym.isBefore(openFrom)) {
                    flag = "OPEN";
                } else if (n == 0) {
                    flag = "MISSING";
                    missing.add(ym.toString());
                } else {
                    median = neighborMedian(span, counts, i, openFrom);
                    if (median != null && median >= 20 && n < median * LOW_RATIO) {
                        flag = "LOW";
                        low.add(ym.toString());
                    } else {
                        flag = "OK";
                    }
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("month", ym.toString());
                m.put("count", n);
                m.put("flag", flag);
                if ("LOW".equals(flag)) {
                    m.put("usual", median);
                }
                months.add(m);
            }
            // 열린 두 달 바로 앞 달(신고 기한이 끝난 가장 최근 달)까지는 자료가 있어야 한다.
            YearMonth expected = openFrom.minusMonths(STALE_MONTHS);
            boolean stale = last.isBefore(expected);

            t.put("status", "OK");
            t.put("total", total);
            t.put("first_month", first.toString());
            t.put("last_month", last.toString());
            t.put("max_month_count", maxMonth);
            t.put("missing_months", missing);
            t.put("low_months", low);
            t.put("stale", stale);
            t.put("months", months);
            tables.add(t);

            okTables++;
            totalRows += total;
            missingTotal += missing.size();
            lowTotal += low.size();
            if (stale) {
                staleTables++;
                alerts.add(alert("danger", spec.label() + "의 마지막 자료가 " + last + " 입니다. " + expected
                        + " 까지는 들어와 있어야 합니다. 수집이 멈췄는지 scheduler 로그를 확인하세요."));
            }
            if (!missing.isEmpty()) {
                alerts.add(alert("danger", spec.label() + "에 자료가 0건인 달이 " + missing.size() + "개 있습니다(" + preview(missing) + ")."));
            }
            if (!low.isEmpty()) {
                alerts.add(alert("warn", spec.label() + "에 앞뒤 달보다 유난히 적게 들어온 달이 " + low.size() + "개 있습니다("
                        + preview(low) + "). 수집 도중 끊겼을 수 있습니다."));
            }
        }

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("tables", SPECS.size());
        summary.put("ok_tables", okTables);
        summary.put("total_rows", totalRows);
        summary.put("first_month", globalFirst == null ? null : globalFirst.toString());
        summary.put("current_month", current.toString());
        summary.put("open_from", openFrom.toString());
        summary.put("missing_months", missingTotal);
        summary.put("low_months", lowTotal);
        summary.put("stale_tables", staleTables);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ready", true);
        r.put("summary", summary);
        r.put("tables", tables);
        r.put("alerts", alerts);
        return r;
    }

    /** 앞뒤 {@value #NEIGHBOR}달(자기 · 열린 달 · 0건 빼고)의 가운데값. 이웃이 셋보다 적으면 판단하지 않는다. */
    private static Long neighborMedian(List<YearMonth> span, Map<YearMonth, Long> counts, int i, YearMonth openFrom) {
        List<Long> vals = new ArrayList<>();
        for (int k = Math.max(0, i - NEIGHBOR); k <= Math.min(span.size() - 1, i + NEIGHBOR); k++) {
            YearMonth ym = span.get(k);
            long v = counts.getOrDefault(ym, 0L);
            if (k != i && v > 0 && ym.isBefore(openFrom)) {
                vals.add(v);
            }
        }
        if (vals.size() < 3) {
            return null;
        }
        vals.sort(Long::compare);
        int mid = vals.size() / 2;
        return vals.size() % 2 == 1 ? vals.get(mid) : (vals.get(mid - 1) + vals.get(mid)) / 2;
    }

    private static String preview(List<String> months) {
        if (months.size() <= 4) {
            return String.join(", ", months);
        }
        return String.join(", ", months.subList(0, 3)) + " 외 " + (months.size() - 3) + "개";
    }

    private static Map<String, Object> alert(String level, String message) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("level", level);
        a.put("message", message);
        return a;
    }
}
