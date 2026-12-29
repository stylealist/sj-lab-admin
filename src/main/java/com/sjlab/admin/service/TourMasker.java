package com.sjlab.admin.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 둘러보기 모드(관리자가 아닌 로그인 계정) 응답에서 개인정보·내부 정보를 가린다(2026-12-18 사용자 지정).
 *
 * <p>포트폴리오로 공개하는 화면이라 숫자·차트·상태는 그대로 보여 주고, 사람을 알아볼 수 있는 값과
 * 내부 주소만 가린다. <b>원본 맵(캐시에 들어 있는 값)을 고치지 않고 복사본을 만들어</b> 가린다 —
 * 캐시를 고치면 관리자에게도 가린 값이 나간다.
 *
 * <ul>
 *   <li>아이디 → 응답 안에서 순서대로 붙인 "회원 01" 같은 이름(같은 응답 안에서는 같은 사람이 같은 이름).
 *       아이디를 해시하지 않는 까닭은 아이디 후보를 넣어 보면 거꾸로 찾을 수 있어서다.</li>
 *   <li>단지 이름·동 이름(누가 어디에 관심 있는지) → "(가림)"</li>
 *   <li>API 키 앞자리 · 키 이름 → 가림</li>
 *   <li>서비스 인스턴스의 내부 주소·포트 → 가림</li>
 * </ul>
 */
public final class TourMasker {

    public static final String HIDDEN = "(가림)";

    private TourMasker() {
    }

    /** 회원 현황: 아이디·관심 단지·동 이름을 가린다. 건수와 시각은 그대로 둔다. */
    public static Map<String, Object> members(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        Pseudonyms names = new Pseudonyms("회원");

        List<Map<String, Object>> users = new ArrayList<>();
        for (Map<String, Object> row : rows(source.get("users"))) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put("username", names.of(row.get("username")));
            users.add(copy);
        }
        if (source.containsKey("users")) {
            result.put("users", users);
        }

        List<Map<String, Object>> activities = new ArrayList<>();
        for (Map<String, Object> row : rows(source.get("recent_activities"))) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put("username", names.of(row.get("username")));
            copy.put("target_name", HIDDEN);
            // 관심 단지의 동 이름은 지역을 드러낸다. 임장·계획의 날짜·상태는 그대로 둔다.
            if ("FAVORITE".equals(String.valueOf(row.get("activity_type")))) {
                copy.put("sub_info", "");
            }
            activities.add(copy);
        }
        if (source.containsKey("recent_activities")) {
            result.put("recent_activities", activities);
        }
        result.put("masked", true);
        return result;
    }

    /** API 사용량: 키 주인·키 앞자리·키 이름을 가린다. 호출 수·한도·상태는 그대로 둔다. */
    public static Map<String, Object> openApi(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        Pseudonyms names = new Pseudonyms("회원");
        List<Map<String, Object>> keys = new ArrayList<>();
        for (Map<String, Object> row : rows(source.get("keys"))) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put("owner_username", names.of(row.get("owner_username")));
            copy.put("key_prefix", "****");
            Object label = row.get("label");
            copy.put("label", label == null || String.valueOf(label).isBlank() ? label : HIDDEN);
            // 정지 사유에는 사람 · 사정이 적힐 수 있다(2026-12-22). 정지 여부와 한도는 그대로 둔다.
            Object reason = row.get("suspend_reason");
            if (reason != null && !String.valueOf(reason).isBlank()) {
                copy.put("suspend_reason", HIDDEN);
            }
            keys.add(copy);
        }
        if (source.containsKey("keys")) {
            result.put("keys", keys);
        }
        result.put("masked", true);
        return result;
    }

    /** 서비스 상태: 인스턴스 내부 주소·포트·인스턴스 ID 를 가린다. 개수·상태·응답 시간은 그대로 둔다. */
    public static Map<String, Object> services(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows(source.get("items"))) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            List<Map<String, Object>> instances = new ArrayList<>();
            int n = 0;
            for (Map<String, Object> inst : rows(row.get("instances"))) {
                Map<String, Object> instCopy = new LinkedHashMap<>(inst);
                n++;
                instCopy.put("instance_id", "instance-" + n);
                instCopy.put("host", "인스턴스 " + n + " · 내부 주소 가림");
                instCopy.put("port", null);
                instances.add(instCopy);
            }
            if (row.containsKey("instances")) {
                copy.put("instances", instances);
            }
            items.add(copy);
        }
        if (source.containsKey("items")) {
            result.put("items", items);
        }
        result.put("masked", true);
        return result;
    }

    /**
     * 접속 현황: 사람별 · 최근 접속의 아이디는 가명으로, IP 는 앞 두 마디만 남긴다(2026-12-18).
     * 두 목록이 같은 가명을 쓴다 — 같은 사람이 목록마다 다른 이름이면 읽을 수 없다.
     */
    public static Map<String, Object> visits(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        Pseudonyms names = new Pseudonyms("회원");
        for (String key : new String[] {"people", "recent"}) {
            if (!source.containsKey(key)) {
                continue;
            }
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> row : rows(source.get(key))) {
                Map<String, Object> copy = new LinkedHashMap<>(row);
                copy.put("username", names.of(row.get("username")));
                copy.put("client_ip", maskIp(row.get("client_ip")));
                rows.add(copy);
            }
            result.put(key, rows);
        }
        if (source.containsKey("viewer_ip")) {
            result.put("viewer_ip", maskIp(source.get("viewer_ip")));
        }
        result.put("masked", true);
        return result;
    }

    /** 123.45.67.89 → 123.45.*.* / IPv6 는 앞 두 마디 + :* / 모르는 모양은 (가림). */
    static String maskIp(Object raw) {
        if (raw == null) {
            return null;
        }
        String ip = String.valueOf(raw).trim();
        if (ip.isEmpty()) {
            return "";
        }
        String[] v4 = ip.split("\\.");
        if (v4.length == 4) {
            return v4[0] + "." + v4[1] + ".*.*";
        }
        if (ip.contains(":")) {
            String[] v6 = ip.split(":");
            if (v6.length >= 2) {
                return v6[0] + ":" + v6[1] + ":*";
            }
        }
        return HIDDEN;
    }

    /**
     * 데이터 관리 줄: 단지 · 시설명, 주소, 좌표, 전화를 가린다.
     * 금액 · 좌표 상태 · 건수는 그대로 둔다. 원본 맵은 고치지 않는다.
     */
    public static Map<String, Object> dataRows(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        List<Map<String, Object>> maskedRows = new ArrayList<>();
        for (Map<String, Object> row : rows(source.get("rows"))) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            for (String key : HIDE_IN_DATA) {
                if (copy.containsKey(key) && copy.get(key) != null && !String.valueOf(copy.get(key)).isBlank()) {
                    copy.put(key, HIDDEN);
                }
            }
            maskedRows.add(copy);
        }
        if (source.containsKey("rows")) {
            result.put("rows", maskedRows);
        }
        result.put("masked", true);
        return result;
    }

    private static final String[] HIDE_IN_DATA = {
            "apt_nm", "offi_nm", "mhouse_nm", "kapt_name", "kapt_addr", "umd_nm", "jibun", "road_nm", "road_addr", "sgg_nm",
            "school_nm", "park_nm", "library_nm", "market_nm", "bplc_nm", "daycare_nm",
            "fclty_nm", "adres", "rn_adres", "duty_name", "duty_addr", "duty_tel1",
            "cctv_name", "stop_name", "city_name", "lnmadr", "rdnmadr", "signgu_nm",
            "lon", "lat", "coordx", "coordy", "wgs84_lon", "wgs84_lat", "x", "y",
            "phone_number", "telno", "project_name", "owner", "pnu"
    };

    /** 가릴 것이 없는 응답(종합 · 배치)에도 둘러보기 표시만 붙인다. */
    /** 공지 목록: 글 · 기간 · 상태는 그대로(사이트에 공개되는 값이다), 쓴 사람 · 고친 사람만 가린다(2026-12-22). */
    public static Map<String, Object> notices(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows(source.get("items"))) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            copy.put("created_by", row.get("created_by") == null ? null : "관리자");
            copy.put("updated_by", row.get("updated_by") == null ? null : "관리자");
            items.add(copy);
        }
        if (source.containsKey("items")) {
            result.put("items", items);
        }
        result.put("masked", true);
        return result;
    }

    /**
     * DB 상태판(2026-12-23): DB 계정 이름 → "계정 01", 프로그램 이름 → 종류("서버(JDBC)" · "DB 도구"),
     * 쿼리 글 → (가림). 연결 수 · 크기 · 표 이름 · 시간은 그대로 둔다(표 구성은 공개 저장소에 있다).
     * 프로그램 이름에는 도구에서 연 파일 이름이 붙어 온다(예: SQL 편집기 창 이름).
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> db(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        Pseudonyms names = new Pseudonyms("계정");
        if (source.get("connections") instanceof Map<?, ?> conn) {
            Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) conn);
            List<Map<String, Object>> accounts = new ArrayList<>();
            for (Map<String, Object> row : rows(conn.get("by_account"))) {
                Map<String, Object> r = new LinkedHashMap<>(row);
                r.put("usename", names.of(row.get("usename")));
                r.put("application_name", row.get("app_kind"));
                accounts.add(r);
            }
            copy.put("by_account", accounts);
            result.put("connections", copy);
        }
        if (source.get("activity") instanceof Map<?, ?> act) {
            Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) act);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Map<String, Object> row : rows(act.get("items"))) {
                Map<String, Object> r = new LinkedHashMap<>(row);
                r.put("usename", names.of(row.get("usename")));
                r.put("application_name", row.get("app_kind"));
                r.put("query", row.get("query") == null ? null : HIDDEN);
                items.add(r);
            }
            copy.put("items", items);
            result.put("activity", copy);
        }
        result.put("masked", true);
        return result;
    }

    /**
     * 배포 · 가동 현황(2026-12-23): 노드 이름과 Eureka 인스턴스 이름(내부 주소가 들어 있다)을 가린다.
     * 판 · 가동 시간 · 재시작 · 메모리 숫자는 그대로다. 원본(캐시)은 고치지 않는다.
     */
    public static Map<String, Object> deploys(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        Map<String, String> nodes = new LinkedHashMap<>();
        int instance = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : rows(source.get("items"))) {
            Map<String, Object> copy = new LinkedHashMap<>(row);
            boolean eureka = "Eureka".equals(row.get("kind"));
            List<Map<String, Object>> pods = new ArrayList<>();
            for (Map<String, Object> pod : rows(row.get("pods"))) {
                Map<String, Object> podCopy = new LinkedHashMap<>(pod);
                Object node = podCopy.get("node");
                if (node != null) {
                    podCopy.put("node", nodes.computeIfAbsent(String.valueOf(node), k -> "노드 " + (nodes.size() + 1)));
                }
                if (eureka) {
                    podCopy.put("name", "instance-" + (++instance));
                }
                pods.add(podCopy);
            }
            if (row.containsKey("pods")) {
                copy.put("pods", pods);
            }
            items.add(copy);
        }
        if (source.containsKey("items")) {
            result.put("items", items);
        }
        result.put("masked", true);
        return result;
    }

    public static Map<String, Object> markOnly(Map<String, Object> source) {
        Map<String, Object> result = new LinkedHashMap<>(source);
        result.put("masked", true);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Object value) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    out.add((Map<String, Object>) m);
                }
            }
        }
        return out;
    }

    /** 응답 하나 안에서 같은 아이디에 같은 가명을 붙인다. */
    static final class Pseudonyms {
        private final String prefix;
        private final Map<String, String> assigned = new LinkedHashMap<>();

        Pseudonyms(String prefix) {
            this.prefix = prefix;
        }

        String of(Object raw) {
            if (raw == null || String.valueOf(raw).isBlank()) {
                return raw == null ? null : "";
            }
            return assigned.computeIfAbsent(String.valueOf(raw),
                    k -> String.format("%s %02d", prefix, assigned.size() + 1));
        }
    }
}
