package com.sjlab.admin.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 데이터 관리 화면이 열 수 있는 표 목록.
 *
 * <p>표 이름과 칸 이름은 이 목록에만 둔다. 요청 값을 SQL 에 그대로 붙이지 않는다.
 * 회원 표와 API 키 표는 넣지 않는다. 도형 칸과 원천 JSON 칸도 읽지 않는다.
 */
public final class DataBrowseCatalog {

    public static final int PAGE_SIZE = 50;
    public static final int MAX_PAGE = 200;

    private static final List<TableSpec> TABLES = build();

    private DataBrowseCatalog() {
    }

    public static List<TableSpec> tables() {
        return TABLES;
    }

    public static TableSpec find(String tableName) {
        if (tableName == null) {
            return null;
        }
        for (TableSpec spec : TABLES) {
            if (spec.tableName.equals(tableName)) {
                return spec;
            }
        }
        return null;
    }

    private static List<TableSpec> build() {
        List<TableSpec> list = new ArrayList<>();
        list.add(complex(
                "estate.apt_complex",
                "아파트 단지 · 좌표",
                "apt_nm",
                List.of("apt_nm", "jibun", "road_nm", "umd_nm", "apt_seq"),
                "apt_seq",
                cols(
                        "apt_seq", "단지 키",
                        "apt_nm", "단지",
                        "sgg_cd", "시군구",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "road_nm", "도로명",
                        "build_year", "건축년도",
                        "lon", "경도",
                        "lat", "위도",
                        "geocode_status", "좌표 상태",
                        "geocode_source", "좌표 출처",
                        "trade_count", "매매",
                        "rent_count", "전월세")));
        list.add(complex(
                "estate.offi_complex",
                "오피스텔 단지 · 좌표",
                "offi_nm",
                List.of("offi_nm", "jibun", "road_addr", "umd_nm", "offi_seq", "sgg_nm"),
                "offi_seq",
                cols(
                        "offi_seq", "단지 키",
                        "offi_nm", "이름",
                        "sgg_cd", "시군구",
                        "sgg_nm", "시군구 이름",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "road_addr", "도로명",
                        "build_year", "건축년도",
                        "lon", "경도",
                        "lat", "위도",
                        "pnu", "필지번호",
                        "geocode_status", "좌표 상태",
                        "trade_count", "매매",
                        "rent_count", "전월세")));
        // 단지 기본 정보(K-apt, 2026-12-28). 원천 응답 JSON(raw_*) · 주소 세부 칸은 읽지 않는다.
        list.add(new TableSpec(
                "estate.apt_kapt",
                "부동산",
                "아파트 단지 기본 정보(K-apt)",
                "browse",
                null,
                List.of("kapt_name", "kapt_code", "apt_seq", "kapt_addr", "builder"),
                "kapt_code",
                false,
                cols(
                        "kapt_code", "단지 코드",
                        "kapt_name", "단지",
                        "sgg_cd", "시군구",
                        "kapt_addr", "주소",
                        "households", "세대수",
                        "dong_cnt", "동수",
                        "top_floor", "최고층",
                        "use_date", "사용승인",
                        "heat_type", "난방",
                        "builder", "시공사",
                        "parking_ground", "주차(지상)",
                        "parking_under", "주차(지하)",
                        "basis_status", "기본 정보",
                        "detail_status", "상세 정보",
                        "apt_seq", "실거래 단지 키",
                        "match_method", "맞춘 방법")));
        list.add(trade(
                "estate.apt_trade",
                "아파트 매매 실거래",
                "apt_trade",
                "apt_nm",
                cols(
                        "id", "번호",
                        "apt_nm", "단지",
                        "apt_seq", "단지 키",
                        "sgg_cd", "시군구",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "exclu_use_ar", "전용면적",
                        "floor", "층",
                        "deal_day", "일",
                        "deal_amount", "금액(만원)",
                        "dealing_gbn", "거래",
                        "cdeal_type", "해제")));
        list.add(trade(
                "estate.apt_rent",
                "아파트 전월세 실거래",
                "apt_rent",
                "apt_nm",
                cols(
                        "id", "번호",
                        "apt_nm", "단지",
                        "apt_seq", "단지 키",
                        "sgg_cd", "시군구",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "exclu_use_ar", "전용면적",
                        "floor", "층",
                        "deal_day", "일",
                        "deposit", "보증금(만원)",
                        "monthly_rent", "월세(만원)")));
        list.add(trade(
                "estate.offi_trade",
                "오피스텔 매매 실거래",
                "offi_trade",
                "offi_nm",
                cols(
                        "id", "번호",
                        "offi_nm", "이름",
                        "sgg_cd", "시군구",
                        "sgg_nm", "시군구 이름",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "exclu_use_ar", "전용면적",
                        "floor", "층",
                        "deal_day", "일",
                        "deal_amount", "금액(만원)",
                        "dealing_gbn", "거래",
                        "cdeal_type", "해제")));
        list.add(trade(
                "estate.offi_rent",
                "오피스텔 전월세 실거래",
                "offi_rent",
                "offi_nm",
                cols(
                        "id", "번호",
                        "offi_nm", "이름",
                        "sgg_cd", "시군구",
                        "sgg_nm", "시군구 이름",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "exclu_use_ar", "전용면적",
                        "floor", "층",
                        "deal_day", "일",
                        "deposit", "보증금(만원)",
                        "monthly_rent", "월세(만원)")));

        // 연립다세대 · 단독다가구(2026-12-24). 임장 노트의 빌라 탭이 쓰는 표인데 여기서 빠져 있었다.
        // 단독다가구는 단지 표가 없다(읍면동 대표 핀) — 거래 표만 둔다. 이름 칸이 없어 동으로 찾는다.
        list.add(complex(
                "estate.rh_complex",
                "연립다세대 단지 · 좌표",
                "mhouse_nm",
                List.of("mhouse_nm", "jibun", "road_addr", "umd_nm", "rh_seq", "sgg_nm"),
                "rh_seq",
                cols(
                        "rh_seq", "단지 키",
                        "mhouse_nm", "이름",
                        "house_type", "유형",
                        "sgg_cd", "시군구",
                        "sgg_nm", "시군구 이름",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "road_addr", "도로명",
                        "build_year", "건축년도",
                        "lon", "경도",
                        "lat", "위도",
                        "pnu", "필지번호",
                        "geocode_status", "좌표 상태",
                        "trade_count", "매매",
                        "rent_count", "전월세")));
        list.add(trade(
                "estate.rh_trade",
                "연립다세대 매매 실거래",
                "rh_trade",
                "mhouse_nm",
                cols(
                        "id", "번호",
                        "mhouse_nm", "이름",
                        "house_type", "유형",
                        "sgg_cd", "시군구",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "exclu_use_ar", "전용면적",
                        "land_ar", "대지권면적",
                        "floor", "층",
                        "deal_day", "일",
                        "deal_amount", "금액(만원)",
                        "dealing_gbn", "거래",
                        "cdeal_type", "해제")));
        list.add(trade(
                "estate.rh_rent",
                "연립다세대 전월세 실거래",
                "rh_rent",
                "mhouse_nm",
                cols(
                        "id", "번호",
                        "mhouse_nm", "이름",
                        "house_type", "유형",
                        "sgg_cd", "시군구",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "exclu_use_ar", "전용면적",
                        "floor", "층",
                        "deal_day", "일",
                        "deposit", "보증금(만원)",
                        "monthly_rent", "월세(만원)")));
        list.add(trade(
                "estate.sh_trade",
                "단독다가구 매매 실거래",
                "sh_trade",
                "umd_nm",
                cols(
                        "id", "번호",
                        "house_type", "유형",
                        "sgg_cd", "시군구",
                        "umd_nm", "동",
                        "jibun", "지번",
                        "total_floor_ar", "연면적",
                        "plottage_ar", "대지면적",
                        "build_year", "건축년도",
                        "deal_day", "일",
                        "deal_amount", "금액(만원)",
                        "dealing_gbn", "거래",
                        "cdeal_type", "해제")));
        list.add(trade(
                "estate.sh_rent",
                "단독다가구 전월세 실거래",
                "sh_rent",
                "umd_nm",
                cols(
                        "id", "번호",
                        "house_type", "유형",
                        "sgg_cd", "시군구",
                        "umd_nm", "동",
                        "total_floor_ar", "연면적",
                        "build_year", "건축년도",
                        "deal_day", "일",
                        "deposit", "보증금(만원)",
                        "monthly_rent", "월세(만원)")));

        list.add(map("map.cctv_info", "도로 CCTV", "cctv_name", List.of("cctv_name"), "id",
                cols("id", "번호", "cctv_name", "이름", "cctv_type", "종류", "coordx", "경도", "coordy", "위도")));
        list.add(map("map.bus_stop_info", "버스정류장", "stop_name", List.of("stop_name", "city_name", "stop_code"), "id",
                cols("id", "번호", "stop_name", "이름", "stop_code", "정류장 번호", "city_name", "도시", "lon", "경도", "lat", "위도")));
        list.add(map("map.convenience_store", "편의점", "fclty_nm", List.of("fclty_nm", "adres", "rn_adres"), "objt_id",
                cols("objt_id", "번호", "fclty_nm", "이름", "adres", "지번", "rn_adres", "도로명", "x", "경도", "y", "위도")));
        list.add(map("map.hospital", "병원", "duty_name", List.of("duty_name", "duty_addr"), "id",
                cols("id", "번호", "duty_name", "이름", "duty_addr", "주소", "duty_tel1", "전화", "wgs84_lon", "경도", "wgs84_lat", "위도")));
        list.add(map("map.pharmacy", "약국", "duty_name", List.of("duty_name", "duty_addr"), "id",
                cols("id", "번호", "duty_name", "이름", "duty_addr", "주소", "duty_tel1", "전화", "wgs84_lon", "경도", "wgs84_lat", "위도")));
        list.add(map("map.government_office", "관공서", "fclty_nm", List.of("fclty_nm", "adres", "rn_adres"), "objt_id",
                cols("objt_id", "번호", "fclty_nm", "이름", "fclty_ty", "종류", "adres", "지번", "rn_adres", "도로명", "telno", "전화")));
        list.add(map("map.school", "초·중·고 학교", "school_nm", List.of("school_nm", "lnmadr", "rdnmadr"), "school_id",
                cols("school_id", "번호", "school_nm", "이름", "school_level", "학교급", "operation_state", "운영", "lnmadr", "지번", "rdnmadr", "도로명", "lon", "경도", "lat", "위도")));
        list.add(map("map.park", "도시공원", "park_nm", List.of("park_nm", "lnmadr", "rdnmadr"), "park_id",
                cols("park_id", "번호", "park_nm", "이름", "park_se", "종류", "lnmadr", "지번", "rdnmadr", "도로명", "lon", "경도", "lat", "위도")));
        list.add(map("map.library", "도서관", "library_nm", List.of("library_nm", "rdnmadr", "signgu_nm"), "library_id",
                cols("library_id", "번호", "library_nm", "이름", "library_se", "종류", "signgu_nm", "시군구", "rdnmadr", "도로명", "lon", "경도", "lat", "위도")));
        list.add(map("map.market", "전통시장", "market_nm", List.of("market_nm", "lnmadr", "rdnmadr"), "market_id",
                cols("market_id", "번호", "market_nm", "이름", "market_se", "종류", "lnmadr", "지번", "rdnmadr", "도로명", "lon", "경도", "lat", "위도")));
        list.add(map("map.mart", "대형마트·백화점", "bplc_nm", List.of("bplc_nm", "rdnmadr", "lnmadr"), "mng_no",
                cols("mng_no", "관리번호", "bplc_nm", "점포명", "bzstat_se_nm", "업태", "stor_se_nm", "규모", "dtl_sals_stts_nm", "영업상태", "rdnmadr", "도로명", "lnmadr", "지번", "phone_number", "전화", "lon", "경도", "lat", "위도")));
        list.add(map("map.daycare", "어린이집", "daycare_nm", List.of("daycare_nm", "rdnmadr"), "daycare_id",
                cols("daycare_id", "번호", "daycare_nm", "이름", "daycare_se", "종류", "oper_status", "운영", "rdnmadr", "주소", "lon", "경도", "lat", "위도")));

        list.add(new TableSpec(
                "qfield.facility_total_view",
                "현장 시설물",
                "현장조사 통합 뷰",
                "browse",
                null,
                List.of("project_name", "source_table", "total_id"),
                "total_id",
                false,
                cols(
                        "total_id", "번호",
                        "source_table", "원본 표",
                        "project_name", "프로젝트",
                        "owner", "소유",
                        "use_yn", "사용",
                        "update_at", "수정 시각")));
        // 시설물 내업 기록(2026-12-24). 담당자 이름 · 전화 · 업체 · 계약 칸과 자유 글(작업 내용 · 비고)은 읽지 않는다.
        list.add(new TableSpec(
                "map.facility_office_work",
                "현장 시설물",
                "시설물 내업 기록",
                "browse",
                null,
                List.of("total_id", "work_status"),
                "work_id desc",
                false,
                cols(
                        "work_id", "번호",
                        "total_id", "시설물",
                        "work_status", "상태",
                        "plan_date", "계획일",
                        "complete_date", "완료일",
                        "use_yn", "사용",
                        "reg_date", "등록 시각",
                        "update_at", "수정 시각")));
        return List.copyOf(list);
    }

    private static TableSpec trade(String table, String label, String kind, String nameCol, List<Column> columns) {
        // 최근 거래가 위로 오게 한다(2026-12-22). 조회 전에 보이는 첫 화면이 그 달의 가장 최근 거래다.
        return new TableSpec(table, "부동산", label, "trade", kind, List.of(nameCol), "deal_day desc, id desc", false, columns);
    }

    private static TableSpec complex(
            String table, String label, String nameCol, List<String> search, String orderBy, List<Column> columns) {
        return new TableSpec(table, "부동산", label, "complex", null, search, orderBy, true, columns);
    }

    private static TableSpec map(
            String table, String label, String nameCol, List<String> search, String orderBy, List<Column> columns) {
        return new TableSpec(table, "지도 · 주변시설", label, "browse", null, search, orderBy, false, columns);
    }

    private static List<Column> cols(String... pairs) {
        List<Column> columns = new ArrayList<>();
        for (int i = 0; i < pairs.length; i += 2) {
            columns.add(new Column(pairs[i], pairs[i + 1]));
        }
        return List.copyOf(columns);
    }

    public static final class Column {
        public final String name;
        public final String label;

        Column(String name, String label) {
            this.name = name;
            this.label = label;
        }

        Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("name", name);
            map.put("label", label);
            return map;
        }
    }

    public static final class TableSpec {
        public final String tableName;
        public final String domain;
        public final String label;
        public final String kind;
        public final String tradeKind;
        public final List<String> searchColumns;
        public final String orderBy;
        public final boolean missingCoord;
        public final List<Column> columns;

        TableSpec(
                String tableName,
                String domain,
                String label,
                String kind,
                String tradeKind,
                List<String> searchColumns,
                String orderBy,
                boolean missingCoord,
                List<Column> columns) {
            this.tableName = tableName;
            this.domain = domain;
            this.label = label;
            this.kind = kind;
            this.tradeKind = tradeKind;
            this.searchColumns = searchColumns;
            this.orderBy = orderBy;
            this.missingCoord = missingCoord;
            this.columns = columns;
        }

        public Map<String, Object> toMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("table_name", tableName);
            map.put("domain", domain);
            map.put("label", label);
            map.put("kind", kind);
            map.put("searchable", !searchColumns.isEmpty());
            map.put("missing_coord", missingCoord);
            map.put("needs_period", "trade".equals(kind));
            List<Map<String, Object>> columnMaps = new ArrayList<>();
            for (Column column : columns) {
                columnMaps.add(column.toMap());
            }
            map.put("columns", columnMaps);
            return map;
        }
    }
}
