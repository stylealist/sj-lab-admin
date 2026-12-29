package com.sjlab.admin.mapper;

import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/**
 * 관리자 페이지 읽기 전용 MyBatis 매퍼.
 *
 * <p>모든 조회는 {@code readOnly} 커넥션에서 실행되며, 존재하지 않거나 권한이 없는 표는
 * 서비스가 {@link #selectTableAccessible(String)} 로 먼저 걸러 낸다.
 */
@Mapper
public interface AdminMapper {

    Integer selectPing();

    Boolean selectTableAccessible(@Param("tableName") String tableName);

    // ── 회원 현황 (member 스키마) ───────────────────────────────────────────
    List<Map<String, Object>> selectFavoriteByUser();

    List<Map<String, Object>> selectRecentByUser();

    List<Map<String, Object>> selectNoteByUser();

    List<Map<String, Object>> selectReviewByUser();


    List<Map<String, Object>> selectReviewFileByUser();


    List<Map<String, Object>> selectReviewListingByUser();

    List<Map<String, Object>> selectPlanByUser();

    List<Map<String, Object>> selectKakaoByUser();

    List<Map<String, Object>> selectRecentFavorites(@Param("limit") int limit);

    List<Map<String, Object>> selectRecentReviews(@Param("limit") int limit);

    List<Map<String, Object>> selectRecentPlans(@Param("limit") int limit);

    // ── OpenAPI 사용량 (api 스키마) ─────────────────────────────────────────
    Map<String, Object> selectOpenApiKeySummary();

    Map<String, Object> selectOpenApiUsageSummary(@Param("days") int days);

    List<Map<String, Object>> selectOpenApiDailyUsage(@Param("days") int days);

    List<Map<String, Object>> selectOpenApiByApi(@Param("days") int days);

    List<Map<String, Object>> selectOpenApiKeys(@Param("days") int days);

    // ── 배치 적재 현황 (estate / map / qfield) ──────────────────────────────
    Long selectTableRowEstimate(@Param("tableName") String tableName);

    Map<String, Object> selectEstateLatestBound(@Param("kind") String kind);

    String selectEstateLatestLoad(
            @Param("kind") String kind,
            @Param("dealYear") int dealYear,
            @Param("dealMonth") int dealMonth);

    Map<String, Object> selectComplexBatchStats(@Param("kind") String kind);

    /** 단지 기본 정보(K-apt) 표 — 전체 · 기본 정보 받은 수 · 실거래 단지와 맞춘 수 · 마지막 갱신(2026-12-28). */
    Map<String, Object> selectKaptBatchStats();

    Map<String, Object> selectOfficeWorkBatchStats();

    Map<String, Object> selectMapTableBatchStats(@Param("kind") String kind);

    Long selectQfieldFacilityCount();

    // ── 사이트 접속 현황 (stats 스키마) ─────────────────────────────────────
    Map<String, Object> selectVisitSummary(@Param("days") int days);

    List<Map<String, Object>> selectVisitDaily(@Param("days") int days);

    List<Map<String, Object>> selectVisitBySite(@Param("days") int days);

    /** username · client_ip 칸 수(2 면 아이디 · IP 를 함께 적는 DB). */
    Integer selectVisitIdentityColumns();

    /** 기간 안에 들어온 사람(아이디 + IP 묶음)별 열람 수 · 처음 · 마지막 · 연 사이트. */
    List<Map<String, Object>> selectVisitPeople(@Param("days") int days, @Param("limit") int limit);

    /** 최근 접속 건별 목록. */
    List<Map<String, Object>> selectVisitRecent(@Param("limit") int limit);
}
