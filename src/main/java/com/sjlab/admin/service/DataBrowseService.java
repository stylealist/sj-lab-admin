package com.sjlab.admin.service;

import com.sjlab.admin.controller.AdminController;
import com.sjlab.admin.mapper.AdminMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Executor;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 수집 표의 줄을 읽기만 한다. 표 이름과 칸 이름은 {@link DataBrowseCatalog} 에서만 가져온다.
 */
@Service
public class DataBrowseService {

    private static final Logger log = LoggerFactory.getLogger(DataBrowseService.class);
    private static final Pattern IDENT = Pattern.compile("[a-z][a-z0-9_]*");
    private static final Pattern SGG = Pattern.compile("\\d{5}");
    private static final DateTimeFormatter KST_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));

    /**
     * 쪽 번호를 그리려고 세는 줄 수의 상한. 볼 수 있는 쪽(200쪽 × 50줄)까지만 센다 —
     * 끝까지 세면 큰 표에서 그 자체가 느리다. 넘으면 {@code total_more} 로 알린다(2026-12-22).
     */
    static final int COUNT_LIMIT = DataBrowseCatalog.MAX_PAGE * DataBrowseCatalog.PAGE_SIZE;

    /** 단지 이름 검색은 지금 쪽에서 이만큼 앞까지 찾아 둔다(쪽 번호를 몇 개 더 보이려고). */
    static final int SEARCH_LOOKAHEAD_PAGES = 4;

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final ObjectProvider<AdminMapper> mapperProvider;
    private final Executor refreshExecutor;

    /**
     * 표 목록은 표마다 권한 · 최신 거래월을 확인해 0.1초 남짓 걸린다. 60초 담아 둔다(2026-12-22).
     * {@link AdminWarmup} 이 10분마다 뒤에서 다시 채우므로 1시간까지는 담아 둔 값을 먼저 준다.
     */
    private final StaleCache<Map<String, Object>> tablesCache =
            new StaleCache<>("데이터 관리 표 목록", 60_000L, 60 * 60_000L);

    public DataBrowseService(
            ObjectProvider<DataSource> dataSourceProvider,
            ObjectProvider<AdminMapper> mapperProvider,
            @Qualifier("adminRefreshExecutor") Executor refreshExecutor) {
        this.dataSourceProvider = dataSourceProvider;
        this.mapperProvider = mapperProvider;
        this.refreshExecutor = refreshExecutor;
    }

    public Map<String, Object> listTables() {
        if (mapperProvider.getIfAvailable() == null || dataSourceProvider.getIfAvailable() == null) {
            return loadTables();
        }
        return tablesCache.get(false, this::loadTables, refreshExecutor);
    }

    /** 기동 직후 표 목록을 미리 채워 둔다. */
    public void warm() {
        if (mapperProvider.getIfAvailable() != null && dataSourceProvider.getIfAvailable() != null) {
            tablesCache.warm(this::loadTables, refreshExecutor);
        }
    }

    private Map<String, Object> loadTables() {
        AdminMapper mapper = mapperProvider.getIfAvailable();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checked_at", KST_FMT.format(Instant.now()));
        if (mapper == null || dataSourceProvider.getIfAvailable() == null) {
            result.put("ready", false);
            result.put("reason", "NOT_CONFIGURED");
            result.put("message", "DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
            result.put("items", List.of());
            return result;
        }
        List<Map<String, Object>> items = new ArrayList<>();
        for (DataBrowseCatalog.TableSpec spec : DataBrowseCatalog.tables()) {
            Map<String, Object> item = spec.toMap();
            boolean accessible = accessible(mapper, spec.tableName);
            item.put("accessible", accessible);
            if (!accessible) {
                item.put("note", "표 없음 또는 조회 권한 없음");
            }
            if (accessible && spec.tradeKind != null) {
                fillLatestPeriod(mapper, spec, item);
            }
            items.add(item);
        }
        result.put("ready", true);
        result.put("page_size", DataBrowseCatalog.PAGE_SIZE);
        result.put("items", items);
        return result;
    }

    public Map<String, Object> listRows(
            String tableName,
            int page,
            String rawQuery,
            Integer year,
            Integer month,
            String sggCd,
            boolean missingCoord) {
        DataBrowseCatalog.TableSpec spec = DataBrowseCatalog.find(tableName);
        if (spec == null) {
            throw new AdminController.BadRequestException("UNKNOWN_TABLE", "열 수 없는 표입니다.");
        }
        if (page < 1 || page > DataBrowseCatalog.MAX_PAGE) {
            throw new AdminController.BadRequestException("INVALID_PAGE", "쪽 번호는 1부터 200까지입니다.");
        }
        String query = cleanQuery(rawQuery);
        AdminMapper mapper = mapperProvider.getIfAvailable();
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        Map<String, Object> result = spec.toMap();
        result.put("checked_at", KST_FMT.format(Instant.now()));
        result.put("page", page);
        result.put("page_size", DataBrowseCatalog.PAGE_SIZE);
        result.put("q", query);
        result.put("missing_coord", missingCoord && spec.missingCoord);
        if (mapper == null || dataSource == null) {
            result.put("ready", false);
            result.put("reason", "NOT_CONFIGURED");
            result.put("message", "DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
            result.put("rows", List.of());
            result.put("has_more", false);
            return result;
        }
        if (!accessible(mapper, spec.tableName)) {
            result.put("ready", false);
            result.put("reason", "UNAVAILABLE");
            result.put("message", "표가 없거나 조회 권한이 없습니다.");
            result.put("rows", List.of());
            result.put("has_more", false);
            return result;
        }
        if ("trade".equals(spec.kind)) {
            // 조회를 누르기 전에도 줄이 보이게 한다(2026-12-22 사용자 요청). 연도 · 월을 비우면 가장 최근 거래월,
            // 시군구를 비우면 전국이다. 기간은 늘 한 달로 묶는다 — 기간 인덱스(deal_year, deal_month)를 타서
            // 전국 한 달(전월세 6만 줄)도 0.1초 안팎이다. 기간까지 풀면 990만 줄을 정렬하게 된다.
            fillLatestPeriod(mapper, spec, result);
            if (year == null || month == null) {
                Object latestYear = result.get("latest_year");
                Object latestMonth = result.get("latest_month");
                if (latestYear == null || latestMonth == null) {
                    result.put("ready", true);
                    result.put("rows", List.of());
                    result.put("has_more", false);
                    result.put("row_count", 0);
                    result.put("total_count", 0);
                    result.put("total_more", false);
                    result.put("last_page", 1);
                    result.put("message", "아직 쌓인 거래가 없습니다.");
                    return result;
                }
                year = (Integer) latestYear;
                month = (Integer) latestMonth;
            }
            String sgg = sggCd == null ? "" : sggCd.trim();
            if (year < 2006 || year > 2100 || month < 1 || month > 12 || (!sgg.isEmpty() && !SGG.matcher(sgg).matches())) {
                throw new AdminController.BadRequestException(
                        "INVALID_FILTER", "연도, 월을 확인해 주세요. 시군구 코드는 비우거나 5자리 숫자로 넣습니다.");
            }
            sggCd = sgg;
            result.put("year", year);
            result.put("month", month);
            result.put("sgg_cd", sgg);
        }

        try {
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            jdbc.setQueryTimeout(45);
            long started = System.currentTimeMillis();
            List<Map<String, Object>> fetched;
            boolean addressSearchSkipped = false;
            long totalCount;
            boolean totalMore;
            if ("complex".equals(spec.kind) && !query.isEmpty()) {
                ComplexSearch found = searchComplex(jdbc, spec, query, missingCoord, page);
                fetched = found.rows;
                addressSearchSkipped = found.addressSearchSkipped;
                totalCount = found.foundCount;
                totalMore = found.mayHaveMore;
            } else {
                QueryParts parts = buildQuery(spec, query, year, month, sggCd, missingCoord, page);
                fetched = jdbc.queryForList(parts.sql, parts.args.toArray());
                QueryParts countParts = buildCountQuery(spec, query, year, month, sggCd, missingCoord);
                Long counted = jdbc.queryForObject(countParts.sql, Long.class, countParts.args.toArray());
                long n = counted == null ? 0L : counted;
                totalMore = n > COUNT_LIMIT;
                totalCount = Math.min(n, COUNT_LIMIT);
            }
            log.info("데이터 조회 {} {}ms", spec.tableName, System.currentTimeMillis() - started);
            boolean hasMore = fetched.size() > DataBrowseCatalog.PAGE_SIZE;
            if (hasMore) {
                fetched = new ArrayList<>(fetched.subList(0, DataBrowseCatalog.PAGE_SIZE));
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> raw : fetched) {
                rows.add(normalize(raw, spec));
            }
            result.put("ready", true);
            result.put("rows", rows);
            result.put("has_more", hasMore);
            result.put("row_count", rows.size());
            // 쪽 번호용. total_more 가 true 면 센 수보다 더 있다는 뜻이다(상한 · 단지 검색의 앞서 찾기).
            long seen = Math.max(totalCount, (long) (page - 1) * DataBrowseCatalog.PAGE_SIZE + rows.size());
            result.put("total_count", seen);
            result.put("total_more", totalMore || hasMore && seen <= (long) page * DataBrowseCatalog.PAGE_SIZE);
            result.put("last_page", lastPage(seen));
            if (addressSearchSkipped) {
                result.put(
                        "message",
                        "주소 검색 인덱스가 아직 없어 이름과 단지 키로만 찾았습니다.");
            }
            return result;
        } catch (AdminController.BadRequestException e) {
            throw e;
        } catch (Exception e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            log.warn("데이터 조회 실패 {}: {} / {}", spec.tableName, e.getClass().getSimpleName(), cause.getMessage());
            result.put("ready", false);
            result.put("reason", "QUERY_FAILED");
            result.put("message", "줄을 읽지 못했습니다.");
            result.put("rows", List.of());
            result.put("has_more", false);
            return result;
        }
    }

    private QueryParts buildQuery(
            DataBrowseCatalog.TableSpec spec,
            String query,
            Integer year,
            Integer month,
            String sggCd,
            boolean missingCoord,
            int page) {
        StringBuilder sql = new StringBuilder("select ");
        for (int i = 0; i < spec.columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(ident(spec.columns.get(i).name));
        }
        sql.append(" from ").append(qualified(spec.tableName));
        List<Object> args = new ArrayList<>();
        appendWhere(sql, args, spec, query, year, month, sggCd, missingCoord);
        if (missingCoord && spec.missingCoord) {
            sql.append(" order by geocode_status, sgg_cd, ").append(orderBy(spec.orderBy));
        } else {
            sql.append(" order by ").append(orderBy(spec.orderBy));
        }
        sql.append(" limit ? offset ?");
        args.add(DataBrowseCatalog.PAGE_SIZE + 1);
        args.add((page - 1) * DataBrowseCatalog.PAGE_SIZE);
        return new QueryParts(sql.toString(), args);
    }

    /** 같은 조건으로 줄 수를 센다. 상한 + 1 까지만 읽어 큰 표에서도 바로 끝난다. */
    private QueryParts buildCountQuery(
            DataBrowseCatalog.TableSpec spec,
            String query,
            Integer year,
            Integer month,
            String sggCd,
            boolean missingCoord) {
        StringBuilder sql = new StringBuilder("select count(*) from (select 1 from ").append(qualified(spec.tableName));
        List<Object> args = new ArrayList<>();
        appendWhere(sql, args, spec, query, year, month, sggCd, missingCoord);
        sql.append(" limit ?) counted");
        args.add(COUNT_LIMIT + 1);
        return new QueryParts(sql.toString(), args);
    }

    private void appendWhere(
            StringBuilder sql,
            List<Object> args,
            DataBrowseCatalog.TableSpec spec,
            String query,
            Integer year,
            Integer month,
            String sggCd,
            boolean missingCoord) {
        List<String> where = new ArrayList<>();
        if ("trade".equals(spec.kind)) {
            where.add("deal_year = ?");
            where.add("deal_month = ?");
            args.add(year);
            args.add(month);
            if (sggCd != null && !sggCd.isBlank()) {
                where.add("sgg_cd = ?");
                args.add(sggCd.trim());
            }
        }
        if (missingCoord && spec.missingCoord) {
            where.add("geocode_status in ('PENDING', 'FAILED', 'SKIPPED')");
        }
        if (!query.isEmpty() && !spec.searchColumns.isEmpty()) {
            List<String> likes = new ArrayList<>();
            for (String column : spec.searchColumns) {
                likes.add("strpos(lower(coalesce(" + ident(column) + "::text, '')), lower(?)) > 0");
                args.add(query);
            }
            where.add("(" + String.join(" or ", likes) + ")");
        }
        if (!where.isEmpty()) {
            sql.append(" where ").append(String.join(" and ", where));
        }
    }

    static int lastPage(long totalCount) {
        long pages = (totalCount + DataBrowseCatalog.PAGE_SIZE - 1) / DataBrowseCatalog.PAGE_SIZE;
        return (int) Math.max(1, Math.min(DataBrowseCatalog.MAX_PAGE, pages));
    }

    /** 목록 순서. 칸 이름 뒤에 {@code desc} 만 붙일 수 있다(그 밖의 말은 막는다). */
    static String orderBy(String orderBy) {
        String[] parts = orderBy.split(",");
        List<String> out = new ArrayList<>();
        for (String part : parts) {
            String[] words = part.trim().split("\\s+");
            if (words.length == 2 && "desc".equals(words[1])) {
                out.add(ident(words[0]) + " desc");
            } else if (words.length == 1) {
                out.add(ident(words[0]));
            } else {
                throw new IllegalStateException("허용되지 않은 순서");
            }
        }
        return String.join(", ", out);
    }

    private static String qualified(String tableName) {
        String[] parts = tableName.split("\\.");
        if (parts.length != 2) {
            throw new IllegalStateException("표 이름 형식");
        }
        return ident(parts[0]) + "." + ident(parts[1]);
    }

    static String ident(String name) {
        if (name == null || !IDENT.matcher(name).matches()) {
            throw new IllegalStateException("허용되지 않은 이름");
        }
        return name;
    }

    private static String cleanQuery(String raw) {
        if (raw == null) {
            return "";
        }
        String query = raw.trim();
        if (query.length() > 40) {
            throw new AdminController.BadRequestException("INVALID_QUERY", "찾는 말은 40자까지입니다.");
        }
        return query;
    }

    private Map<String, Object> normalize(Map<String, Object> raw, DataBrowseCatalog.TableSpec spec) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (DataBrowseCatalog.Column column : spec.columns) {
            Object value = raw.get(column.name);
            if (value == null) {
                value = raw.get(column.name.toUpperCase());
            }
            if (value instanceof Timestamp timestamp) {
                value = KST_FMT.format(timestamp.toInstant());
            }
            row.put(column.name, value);
        }
        return row;
    }

    private void fillLatestPeriod(AdminMapper mapper, DataBrowseCatalog.TableSpec spec, Map<String, Object> item) {
        try {
            Map<String, Object> bound = mapper.selectEstateLatestBound(spec.tradeKind);
            if (bound != null && bound.get("deal_year") != null && bound.get("deal_month") != null) {
                item.put("latest_year", ((Number) bound.get("deal_year")).intValue());
                item.put("latest_month", ((Number) bound.get("deal_month")).intValue());
            }
        } catch (Exception e) {
            log.warn("최신 거래월 조회 실패 {}: {}", spec.tableName, e.getClass().getSimpleName());
        }
    }

    private boolean accessible(AdminMapper mapper, String tableName) {
        try {
            return Boolean.TRUE.equals(mapper.selectTableAccessible(tableName));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 단지 표는 테두리 칸 때문에 줄이 크다. 이름 · 키는 인덱스만 읽고, 주소는 검색 인덱스가 있을 때만 찾는다.
     */
    private ComplexSearch searchComplex(
            JdbcTemplate jdbc,
            DataBrowseCatalog.TableSpec spec,
            String query,
            boolean missingCoord,
            int page) {
        // 지금 쪽 뒤로 몇 쪽을 더 찾아 둔다. 찾은 수로 쪽 번호를 그리고, 다 채워지면 더 있을 수 있다고 알린다.
        int need = Math.min(COUNT_LIMIT, (page + SEARCH_LOOKAHEAD_PAGES) * DataBrowseCatalog.PAGE_SIZE) + 1;
        String nameCol = spec.searchColumns.get(0);
        String keyCol = spec.orderBy;
        Set<String> keys = new TreeSet<>();
        collectNameKeys(jdbc, spec, nameCol, keyCol, query, missingCoord, need, keys);
        collectSeqKeys(jdbc, spec, keyCol, query, missingCoord, need, keys);
        boolean addressReady = hasAddressTrgm(jdbc, spec);
        if (addressReady) {
            collectAddressKeys(jdbc, spec, nameCol, keyCol, query, missingCoord, need, keys);
        }
        List<String> ordered = new ArrayList<>(keys);
        boolean mayHaveMore = ordered.size() >= need;
        int found = Math.min(ordered.size(), COUNT_LIMIT);
        int from = (page - 1) * DataBrowseCatalog.PAGE_SIZE;
        if (from >= ordered.size()) {
            return new ComplexSearch(List.of(), !addressReady, found, mayHaveMore);
        }
        int to = Math.min(ordered.size(), from + DataBrowseCatalog.PAGE_SIZE + 1);
        List<Map<String, Object>> rows = fetchRowsByKeys(jdbc, spec, keyCol, ordered.subList(from, to));
        return new ComplexSearch(rows, !addressReady, found, mayHaveMore);
    }

    private void collectNameKeys(
            JdbcTemplate jdbc,
            DataBrowseCatalog.TableSpec spec,
            String nameCol,
            String keyCol,
            String query,
            boolean missingCoord,
            int need,
            Set<String> keys) {
        int offset = 0;
        while (keys.size() < need) {
            String sql = "select " + ident(nameCol)
                    + " from " + qualified(spec.tableName)
                    + " where strpos(lower(coalesce(" + ident(nameCol) + "::text, '')), lower(?)) > 0"
                    + " order by " + ident(nameCol)
                    + " limit ? offset ?";
            List<String> names = jdbc.query(
                    sql,
                    (rs, rowNum) -> rs.getString(1),
                    query,
                    DataBrowseCatalog.PAGE_SIZE,
                    offset);
            if (names.isEmpty()) {
                return;
            }
            addKeysByNames(jdbc, spec, nameCol, keyCol, names, missingCoord, keys);
            offset += names.size();
            if (names.size() < DataBrowseCatalog.PAGE_SIZE) {
                return;
            }
        }
    }

    private void addKeysByNames(
            JdbcTemplate jdbc,
            DataBrowseCatalog.TableSpec spec,
            String nameCol,
            String keyCol,
            List<String> names,
            boolean missingCoord,
            Set<String> keys) {
        Set<String> uniqueNames = new LinkedHashSet<>();
        for (String name : names) {
            if (name != null && !name.isBlank()) {
                uniqueNames.add(name);
            }
        }
        if (uniqueNames.isEmpty()) {
            return;
        }
        StringBuilder sql = new StringBuilder("select ")
                .append(ident(keyCol))
                .append(" from ")
                .append(qualified(spec.tableName))
                .append(" where ")
                .append(ident(nameCol))
                .append(" in (");
        List<Object> args = new ArrayList<>();
        int i = 0;
        for (String name : uniqueNames) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
            args.add(name);
            i++;
        }
        sql.append(")");
        if (missingCoord && spec.missingCoord) {
            sql.append(" and geocode_status in ('PENDING', 'FAILED', 'SKIPPED')");
        }
        List<String> found = jdbc.query(sql.toString(), (rs, rowNum) -> rs.getString(1), args.toArray());
        keys.addAll(found);
    }

    private void collectSeqKeys(
            JdbcTemplate jdbc,
            DataBrowseCatalog.TableSpec spec,
            String keyCol,
            String query,
            boolean missingCoord,
            int need,
            Set<String> keys) {
        StringBuilder sql = new StringBuilder("select ")
                .append(ident(keyCol))
                .append(" from ")
                .append(qualified(spec.tableName))
                .append(" where strpos(lower(")
                .append(ident(keyCol))
                .append("::text), lower(?)) > 0");
        List<Object> args = new ArrayList<>();
        args.add(query);
        if (missingCoord && spec.missingCoord) {
            sql.append(" and geocode_status in ('PENDING', 'FAILED', 'SKIPPED')");
        }
        sql.append(" order by ").append(ident(keyCol)).append(" limit ?");
        args.add(need);
        keys.addAll(jdbc.query(sql.toString(), (rs, rowNum) -> rs.getString(1), args.toArray()));
    }

    private void collectAddressKeys(
            JdbcTemplate jdbc,
            DataBrowseCatalog.TableSpec spec,
            String nameCol,
            String keyCol,
            String query,
            boolean missingCoord,
            int need,
            Set<String> keys) {
        List<String> addressCols = new ArrayList<>();
        for (String column : spec.searchColumns) {
            if (!column.equals(nameCol) && !column.equals(keyCol)) {
                addressCols.add(column);
            }
        }
        if (addressCols.isEmpty()) {
            return;
        }
        StringBuilder sql = new StringBuilder("select ")
                .append(ident(keyCol))
                .append(" from ")
                .append(qualified(spec.tableName))
                .append(" where (");
        List<Object> args = new ArrayList<>();
        String pattern = "%" + escapeLike(query) + "%";
        for (int i = 0; i < addressCols.size(); i++) {
            if (i > 0) {
                sql.append(" or ");
            }
            sql.append("coalesce(")
                    .append(ident(addressCols.get(i)))
                    .append("::text, '') ilike ? escape '\\'");
            args.add(pattern);
        }
        sql.append(")");
        if (missingCoord && spec.missingCoord) {
            sql.append(" and geocode_status in ('PENDING', 'FAILED', 'SKIPPED')");
        }
        sql.append(" order by ").append(ident(keyCol)).append(" limit ?");
        args.add(need);
        keys.addAll(jdbc.query(sql.toString(), (rs, rowNum) -> rs.getString(1), args.toArray()));
    }

    private List<Map<String, Object>> fetchRowsByKeys(
            JdbcTemplate jdbc,
            DataBrowseCatalog.TableSpec spec,
            String keyCol,
            List<String> keys) {
        if (keys.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("select ");
        for (int i = 0; i < spec.columns.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append(ident(spec.columns.get(i).name));
        }
        sql.append(" from ").append(qualified(spec.tableName)).append(" where ").append(ident(keyCol)).append(" in (");
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < keys.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
            args.add(keys.get(i));
        }
        sql.append(") order by ").append(ident(keyCol));
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    private boolean hasAddressTrgm(JdbcTemplate jdbc, DataBrowseCatalog.TableSpec spec) {
        String[] parts = spec.tableName.split("\\.");
        List<String> needed = addressIndexNames(spec.tableName);
        if (needed.isEmpty()) {
            return false;
        }
        StringBuilder sql = new StringBuilder(
                "select count(*) from pg_indexes where schemaname = ? and tablename = ? and indexname in (");
        List<Object> args = new ArrayList<>();
        args.add(parts[0]);
        args.add(parts[1]);
        for (int i = 0; i < needed.size(); i++) {
            if (i > 0) {
                sql.append(", ");
            }
            sql.append("?");
            args.add(needed.get(i));
        }
        sql.append(")");
        Integer count = jdbc.queryForObject(sql.toString(), Integer.class, args.toArray());
        return count != null && count == needed.size();
    }

    static List<String> addressIndexNames(String tableName) {
        if ("estate.apt_complex".equals(tableName)) {
            return List.of(
                    "ix_apt_complex_jibun_trgm",
                    "ix_apt_complex_road_nm_trgm",
                    "ix_apt_complex_umd_nm_trgm");
        }
        if ("estate.offi_complex".equals(tableName)) {
            return List.of(
                    "ix_offi_complex_jibun_trgm",
                    "ix_offi_complex_road_addr_trgm",
                    "ix_offi_complex_umd_nm_trgm",
                    "ix_offi_complex_sgg_nm_trgm");
        }
        return List.of();
    }

    static String escapeLike(String query) {
        return query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private record QueryParts(String sql, List<Object> args) {
    }

    private record ComplexSearch(
            List<Map<String, Object>> rows, boolean addressSearchSkipped, int foundCount, boolean mayHaveMore) {
    }
}
