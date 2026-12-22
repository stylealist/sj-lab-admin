package com.sjlab.admin.service;

import com.sjlab.admin.controller.AdminController.BadRequestException;
import com.sjlab.admin.controller.AdminController.NotReadyException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 사이트 공지(2026-12-22 사용자 요청). 관리자가 관리자 페이지 "공지" 탭에서 쓰고,
 * 다섯 사이트의 로그인 확인 코드가 {@code GET /admin/notices/active} 로 받아 화면 아래쪽에 띄운다.
 *
 * <p>지우지 않는다 — "내리기" 는 {@code use_yn = 'n'} 이다. 사이트에 보이는 목록은 30초 담아 둔다
 * (사이트를 열 때마다 불리므로). 관리자가 저장하면 바로 비워 다음 요청부터 새 값이 나간다.
 * 서버가 여러 대면 다른 서버는 최대 30초 늦게 바뀐다(받아들인 한계).
 */
@Service
public class NoticeService {

    private static final Logger log = LoggerFactory.getLogger(NoticeService.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final String PRIVILEGES = "SELECT,INSERT,UPDATE";

    /** 공지를 띄울 수 있는 사이트(접속 기록의 site 값과 같다). */
    public static final List<String> SITES = List.of("hub", "map", "estate", "openapi", "admin");
    public static final Set<String> LEVELS = Set.of("INFO", "WARN", "CRITICAL");
    static final int MESSAGE_MAX = 300;
    static final int LINK_MAX = 300;
    /** 사이트에 한 번에 보일 공지 수. 넘으면 급한 것 · 최근 것부터. */
    static final int ACTIVE_MAX = 3;
    private static final long ACTIVE_TTL_MS = 30_000L;

    private final ManageStore store;

    private volatile List<Map<String, Object>> activeCache;
    private volatile long activeLoadedAt;

    public NoticeService(ManageStore store) {
        this.store = store;
    }

    public boolean isReady() {
        return store.ready(ManageStore.NOTICE_TABLE, PRIVILEGES);
    }

    /** 관리자 페이지 목록: 최근 100건. 상태(status)는 지금 시각으로 서버가 정한다. */
    public Map<String, Object> listForAdmin() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sites", SITES);
        result.put("message_max", MESSAGE_MAX);
        if (!isReady()) {
            result.put("ready", false);
            result.put("reason", store.jdbc() == null ? "NOT_CONFIGURED" : "TABLE_MISSING");
            result.put("message", store.jdbc() == null
                    ? "DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다."
                    : "공지 표(admin.site_notice)가 없거나 권한이 없습니다. sj-lab/db/admin/admin_site_notice.sql 을 실행하면 60초 안에 켜집니다.");
            result.put("items", List.of());
            return result;
        }
        List<Map<String, Object>> items = store.jdbc().query(
                "select notice_id, message, level, sites, link_url, starts_at, ends_at, use_yn,"
                        + " created_by, created_at, updated_by, updated_at,"
                        + " case when use_yn <> 'y' then 'OFF'"
                        + "      when starts_at > now() then 'SCHEDULED'"
                        + "      when ends_at is not null and ends_at <= now() then 'ENDED'"
                        + "      else 'LIVE' end as status"
                        + " from " + ManageStore.NOTICE_TABLE
                        + " order by (case when use_yn = 'y' and (ends_at is null or ends_at > now()) then 0 else 1 end),"
                        + " starts_at desc, notice_id desc limit 100",
                (rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("notice_id", rs.getLong("notice_id"));
                    row.put("message", rs.getString("message"));
                    row.put("level", rs.getString("level"));
                    row.put("sites", splitSites(rs.getString("sites")));
                    row.put("link_url", rs.getString("link_url"));
                    row.put("starts_at", show(rs.getTimestamp("starts_at")));
                    row.put("ends_at", show(rs.getTimestamp("ends_at")));
                    row.put("status", rs.getString("status"));
                    row.put("created_by", rs.getString("created_by"));
                    row.put("created_at", show(rs.getTimestamp("created_at")));
                    row.put("updated_by", rs.getString("updated_by"));
                    row.put("updated_at", show(rs.getTimestamp("updated_at")));
                    return row;
                });
        result.put("ready", true);
        result.put("checked_at", SHOW.format(Instant.now().atZone(KST)));
        result.put("items", items);
        return result;
    }

    /**
     * 사이트에 띄울 공지. 로그인 없이 부른다 — 글 · 종류 · 링크 · 기간만 내보내고 누가 썼는지는 뺀다.
     * 표가 없거나 DB 가 멈춰도 빈 목록이다(사이트가 오류를 볼 일이 없어야 한다).
     */
    public List<Map<String, Object>> active(String site) {
        String wanted = site == null ? "" : site.trim().toLowerCase();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : loadActive()) {
            @SuppressWarnings("unchecked")
            List<String> sites = (List<String>) row.get("sites");
            if (sites.isEmpty() || sites.contains(wanted)) {
                Map<String, Object> copy = new LinkedHashMap<>(row);
                copy.remove("sites");
                out.add(copy);
                if (out.size() >= ACTIVE_MAX) {
                    break;
                }
            }
        }
        return out;
    }

    private List<Map<String, Object>> loadActive() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> cached = activeCache;
        if (cached != null && now - activeLoadedAt < ACTIVE_TTL_MS) {
            return cached;
        }
        List<Map<String, Object>> fresh;
        try {
            if (!isReady()) {
                fresh = List.of();
            } else {
                fresh = store.jdbc().query(
                        "select notice_id, message, level, sites, link_url, starts_at, ends_at,"
                                + " coalesce(updated_at, created_at) as version_at"
                                + " from " + ManageStore.NOTICE_TABLE
                                + " where use_yn = 'y' and starts_at <= now() and (ends_at is null or ends_at > now())"
                                + " order by (case level when 'CRITICAL' then 0 when 'WARN' then 1 else 2 end),"
                                + " starts_at desc, notice_id desc limit 50",
                        (rs, n) -> {
                            Map<String, Object> row = new LinkedHashMap<>();
                            row.put("notice_id", rs.getLong("notice_id"));
                            // 고치면 사이트에서 다시 보이도록 화면이 "번호 + 이 값" 으로 닫힘을 기억한다.
                            Timestamp version = rs.getTimestamp("version_at");
                            row.put("version", version == null ? "0" : Long.toString(version.getTime()));
                            row.put("message", rs.getString("message"));
                            row.put("level", rs.getString("level"));
                            row.put("link_url", rs.getString("link_url"));
                            row.put("ends_at", show(rs.getTimestamp("ends_at")));
                            row.put("sites", splitSites(rs.getString("sites")));
                            return row;
                        });
            }
        } catch (Exception e) {
            log.warn("공지 읽기 실패: {}", e.getClass().getSimpleName());
            store.forget(ManageStore.NOTICE_TABLE);
            fresh = cached != null ? cached : List.of();
        }
        activeCache = fresh;
        activeLoadedAt = now;
        return fresh;
    }

    public Map<String, Object> create(Map<String, Object> body, String username) {
        requireReady();
        Input in = Input.parse(body, null);
        Long id = store.jdbc().queryForObject(
                "insert into " + ManageStore.NOTICE_TABLE
                        + " (message, level, sites, link_url, starts_at, ends_at, created_by)"
                        + " values (?, ?, ?, ?, coalesce(?, now()), ?, ?) returning notice_id",
                Long.class,
                in.message, in.level, in.sites, in.linkUrl, in.startsAt, in.endsAt, clip(username, 200));
        invalidate();
        log.info("공지 등록: 번호={} 종류={} 사이트={} 쓴 사람={}", id, in.level, in.sites == null ? "전체" : in.sites, username);
        return Map.of("notice_id", id == null ? 0 : id);
    }

    public Map<String, Object> update(long noticeId, Map<String, Object> body, String username) {
        requireReady();
        Input in = Input.parse(body, null);
        int changed = store.jdbc().update(
                "update " + ManageStore.NOTICE_TABLE
                        + " set message = ?, level = ?, sites = ?, link_url = ?,"
                        + " starts_at = coalesce(?, starts_at), ends_at = ?, use_yn = 'y',"
                        + " updated_by = ?, updated_at = now()"
                        + " where notice_id = ?",
                in.message, in.level, in.sites, in.linkUrl, in.startsAt, in.endsAt, clip(username, 200), noticeId);
        if (changed == 0) {
            throw new NotFoundException("NOTICE_NOT_FOUND", "그런 공지가 없습니다.");
        }
        invalidate();
        log.info("공지 수정: 번호={} 고친 사람={}", noticeId, username);
        return Map.of("notice_id", noticeId);
    }

    /** 내리기 — 지우지 않고 use_yn 만 바꾼다. */
    public void takeDown(long noticeId, String username) {
        requireReady();
        int changed = store.jdbc().update(
                "update " + ManageStore.NOTICE_TABLE
                        + " set use_yn = 'n', updated_by = ?, updated_at = now() where notice_id = ? and use_yn = 'y'",
                clip(username, 200), noticeId);
        if (changed == 0) {
            throw new NotFoundException("NOTICE_NOT_FOUND", "그런 공지가 없거나 이미 내렸습니다.");
        }
        invalidate();
        log.info("공지 내림: 번호={} 내린 사람={}", noticeId, username);
    }

    private void invalidate() {
        activeCache = null;
    }

    private void requireReady() {
        if (store.jdbc() == null) {
            throw new NotReadyException("NOT_CONFIGURED", "DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
        }
        if (!isReady()) {
            throw new NotReadyException("TABLE_MISSING",
                    "공지 표(admin.site_notice)가 없거나 권한이 없습니다. sj-lab/db/admin/admin_site_notice.sql 을 먼저 실행해 주세요.");
        }
    }

    static List<String> splitSites(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String part : raw.split(",")) {
            String s = part.trim();
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
        return out;
    }

    private static String show(Timestamp ts) {
        return ts == null ? null : SHOW.format(ts.toInstant().atZone(KST));
    }

    private static String clip(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() > max ? value.substring(0, max) : value;
    }

    /** 화면이 보낸 값을 검사해 SQL 에 넣을 꼴로 바꾼다. 틀리면 400. */
    static final class Input {
        String message;
        String level;
        String sites;
        String linkUrl;
        Timestamp startsAt;
        Timestamp endsAt;

        static Input parse(Map<String, Object> body, Instant nowForTest) {
            if (body == null) {
                throw new BadRequestException("INVALID_BODY", "공지 내용이 비어 있습니다.");
            }
            Input in = new Input();
            String message = text(body.get("message"));
            // 사이트 아래쪽 한 줄에 들어가는 글이라 줄바꿈은 띄어쓰기로 바꾼다.
            message = message == null ? "" : message.replaceAll("\\s*[\\r\\n]+\\s*", " ").trim();
            if (message.isEmpty()) {
                throw new BadRequestException("MESSAGE_REQUIRED", "공지 내용을 적어 주세요.");
            }
            if (message.length() > MESSAGE_MAX) {
                throw new BadRequestException("MESSAGE_TOO_LONG", "공지 내용은 " + MESSAGE_MAX + "자까지입니다.");
            }
            in.message = message;

            String level = text(body.get("level"));
            level = level == null || level.isBlank() ? "INFO" : level.trim().toUpperCase();
            if (!LEVELS.contains(level)) {
                throw new BadRequestException("INVALID_LEVEL", "종류는 INFO(안내) · WARN(점검) · CRITICAL(긴급) 중 하나입니다.");
            }
            in.level = level;

            Set<String> picked = new LinkedHashSet<>();
            Object rawSites = body.get("sites");
            if (rawSites instanceof List<?> list) {
                for (Object o : list) {
                    if (o != null && !String.valueOf(o).isBlank()) {
                        picked.add(String.valueOf(o).trim().toLowerCase());
                    }
                }
            } else if (rawSites instanceof String s) {
                picked.addAll(splitSites(s.toLowerCase()));
            }
            for (String s : picked) {
                if (!SITES.contains(s)) {
                    throw new BadRequestException("INVALID_SITE", "모르는 사이트입니다: " + s);
                }
            }
            // 다섯 곳을 모두 고른 것은 "전체" 와 같다 — 나중에 사이트가 늘어도 따라가게 비워 둔다.
            in.sites = picked.isEmpty() || picked.containsAll(SITES) ? null : String.join(",", picked);

            String link = text(body.get("link_url"));
            if (link != null && !link.isBlank()) {
                link = link.trim();
                if (link.length() > LINK_MAX) {
                    throw new BadRequestException("LINK_TOO_LONG", "링크는 " + LINK_MAX + "자까지입니다.");
                }
                if (!link.matches("(?i)https?://[^\\s\"'<>]+")) {
                    throw new BadRequestException("INVALID_LINK", "링크는 http:// 또는 https:// 로 시작하는 주소만 받습니다.");
                }
                in.linkUrl = link;
            }

            in.startsAt = time(body.get("starts_at"), "시작");
            in.endsAt = time(body.get("ends_at"), "끝");
            Instant start = in.startsAt != null ? in.startsAt.toInstant()
                    : (nowForTest != null ? nowForTest : Instant.now());
            if (in.endsAt != null && !in.endsAt.toInstant().isAfter(start)) {
                throw new BadRequestException("INVALID_PERIOD", "끝나는 시각은 시작보다 뒤여야 합니다.");
            }
            return in;
        }

        private static String text(Object value) {
            return value == null ? null : String.valueOf(value);
        }

        /** "2026-12-22T15:00" 처럼 시간대 없는 값은 한국 시각으로 읽는다(화면의 datetime-local). */
        static Timestamp time(Object value, String label) {
            String raw = text(value);
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String s = raw.trim().replace(' ', 'T');
            try {
                if (s.endsWith("Z") || s.matches(".*[+-]\\d\\d:?\\d\\d$")) {
                    return Timestamp.from(OffsetDateTime.parse(s).toInstant());
                }
                return Timestamp.from(LocalDateTime.parse(s).atZone(KST).toInstant());
            } catch (DateTimeParseException e) {
                throw new BadRequestException("INVALID_TIME", label + " 시각 형식이 올바르지 않습니다(예: 2026-12-22T15:00).");
            }
        }
    }

    public static class NotFoundException extends RuntimeException {
        public final String code;

        public NotFoundException(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
