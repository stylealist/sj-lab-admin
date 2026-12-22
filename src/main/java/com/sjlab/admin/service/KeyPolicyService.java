package com.sjlab.admin.service;

import com.sjlab.admin.controller.AdminController.BadRequestException;
import com.sjlab.admin.controller.AdminController.NotReadyException;
import java.sql.Timestamp;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * OpenAPI 계정별 정지 · 하루 한도(2026-12-22 사용자 요청). 관리자 페이지 "API 사용량" 탭의 키 목록에서 바꾼다.
 *
 * <p>키 표({@code api.openapi_api_key})는 공개 API 서버가 주인이라 고치지 않고,
 * {@code api.openapi_account_policy} 에만 쓴다. 공개 API 서버가 호출 · 발급 때마다 이 표를 읽는다.
 * 계정에 적는 까닭은 키가 계정당 1개이고 주인이 폐기하면 새 키가 저절로 생기기 때문이다 —
 * 키에 적으면 폐기 한 번으로 정지가 풀린다.
 *
 * <p>정지도 아니고 한도도 기본값이면 행을 지운다(되돌리기). 그래서 표에는 손댄 계정만 남는다.
 */
@Service
public class KeyPolicyService {

    private static final Logger log = LoggerFactory.getLogger(KeyPolicyService.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final String PRIVILEGES = "SELECT,INSERT,UPDATE,DELETE";
    static final int QUOTA_MAX = 1_000_000;
    static final int REASON_MAX = 200;

    private final ManageStore store;

    public KeyPolicyService(ManageStore store) {
        this.store = store;
    }

    public boolean isReady() {
        return store.ready(ManageStore.POLICY_TABLE, PRIVILEGES);
    }

    /** 계정 → 정책. 표가 없으면 빈 맵. */
    public Map<String, Map<String, Object>> listPolicies() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (!isReady()) {
            return out;
        }
        try {
            store.jdbc().query(
                    "select owner_username, daily_quota, suspended_yn, suspend_reason, updated_by, updated_at"
                            + " from " + ManageStore.POLICY_TABLE,
                    rs -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        int quota = rs.getInt("daily_quota");
                        row.put("policy_quota", rs.wasNull() ? null : quota);
                        row.put("suspended", "y".equals(rs.getString("suspended_yn")));
                        row.put("suspend_reason", rs.getString("suspend_reason"));
                        row.put("policy_updated_by", rs.getString("updated_by"));
                        Timestamp at = rs.getTimestamp("updated_at");
                        row.put("policy_updated_at", at == null ? null : SHOW.format(at.toInstant().atZone(KST)));
                        out.put(rs.getString("owner_username"), row);
                    });
        } catch (Exception e) {
            log.warn("OpenAPI 계정 정책 읽기 실패: {}", e.getClass().getSimpleName());
            store.forget(ManageStore.POLICY_TABLE);
        }
        return out;
    }

    /**
     * 한 계정의 정책을 정한다.
     *
     * <p>본문: {@code {"owner_username", "daily_quota": 숫자 또는 null(기본값), "suspended": bool, "reason"}}.
     * 키를 한 번도 받은 적 없는 계정은 받지 않는다(오타로 엉뚱한 줄이 생기지 않게).
     */
    public Map<String, Object> apply(Map<String, Object> body, String username) {
        if (store.jdbc() == null) {
            throw new NotReadyException("NOT_CONFIGURED", "DB 접속 정보(ADMIN_DB_URL)가 설정되지 않았습니다.");
        }
        if (!isReady()) {
            throw new NotReadyException("TABLE_MISSING",
                    "정책 표(api.openapi_account_policy)가 없거나 권한이 없습니다. sj-lab/db/api/openapi_account_policy.sql 을 먼저 실행해 주세요.");
        }
        Input in = Input.parse(body);
        Integer known = store.jdbc().queryForObject(
                "select count(*) from api.openapi_api_key where owner_username = ?", Integer.class, in.owner);
        if (known == null || known == 0) {
            throw new NoticeService.NotFoundException("OWNER_NOT_FOUND", "그 계정으로 받은 API 키가 없습니다.");
        }
        try {
            if (!in.suspended && in.quota == null) {
                store.jdbc().update("delete from " + ManageStore.POLICY_TABLE + " where owner_username = ?", in.owner);
                log.info("OpenAPI 계정 정책 되돌림: 계정={} 바꾼 사람={}", in.owner, username);
            } else {
                store.jdbc().update(
                        "insert into " + ManageStore.POLICY_TABLE
                                + " (owner_username, daily_quota, suspended_yn, suspend_reason, updated_by, updated_at)"
                                + " values (?, ?, ?, ?, ?, now())"
                                + " on conflict (owner_username) do update set daily_quota = excluded.daily_quota,"
                                + " suspended_yn = excluded.suspended_yn, suspend_reason = excluded.suspend_reason,"
                                + " updated_by = excluded.updated_by, updated_at = now()",
                        in.owner, in.quota, in.suspended ? "y" : "n", in.suspended ? in.reason : null,
                        username == null ? "" : username);
                log.info("OpenAPI 계정 정책: 계정={} 정지={} 한도={} 바꾼 사람={}",
                        in.owner, in.suspended, in.quota == null ? "기본" : in.quota, username);
            }
        } catch (RuntimeException e) {
            store.forget(ManageStore.POLICY_TABLE);
            throw e;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("owner_username", in.owner);
        result.put("policy_quota", in.quota);
        result.put("suspended", in.suspended);
        result.put("suspend_reason", in.suspended ? in.reason : null);
        return result;
    }

    /** 키 목록 줄에 정책을 붙인다(실제로 적용되는 한도 effective_quota 포함). */
    public static void merge(List<Map<String, Object>> keys, Map<String, Map<String, Object>> policies) {
        for (Map<String, Object> key : keys) {
            Map<String, Object> policy = policies.get(String.valueOf(key.get("owner_username")));
            Object keyQuota = key.get("daily_quota");
            Object policyQuota = policy == null ? null : policy.get("policy_quota");
            key.put("policy_quota", policyQuota);
            key.put("effective_quota", policyQuota != null ? policyQuota : keyQuota);
            key.put("suspended", policy != null && Boolean.TRUE.equals(policy.get("suspended")));
            key.put("suspend_reason", policy == null ? null : policy.get("suspend_reason"));
            key.put("policy_updated_at", policy == null ? null : policy.get("policy_updated_at"));
        }
    }

    static final class Input {
        String owner;
        Integer quota;
        boolean suspended;
        String reason;

        static Input parse(Map<String, Object> body) {
            if (body == null) {
                throw new BadRequestException("INVALID_BODY", "바꿀 내용이 비어 있습니다.");
            }
            Input in = new Input();
            Object owner = body.get("owner_username");
            in.owner = owner == null ? "" : String.valueOf(owner).trim();
            if (in.owner.isEmpty() || in.owner.length() > 200) {
                throw new BadRequestException("OWNER_REQUIRED", "계정(owner_username)을 알려 주세요.");
            }
            Object quota = body.get("daily_quota");
            if (quota != null && !String.valueOf(quota).isBlank()) {
                try {
                    long q = Math.round(Double.parseDouble(String.valueOf(quota).trim()));
                    if (q < 0 || q > QUOTA_MAX) {
                        throw new NumberFormatException();
                    }
                    in.quota = (int) q;
                } catch (NumberFormatException e) {
                    throw new BadRequestException("INVALID_QUOTA", "하루 한도는 0 ~ " + QUOTA_MAX + " 사이 숫자입니다(비우면 기본값).");
                }
            }
            in.suspended = Boolean.TRUE.equals(body.get("suspended")) || "true".equals(String.valueOf(body.get("suspended")));
            Object reason = body.get("reason");
            String r = reason == null ? "" : String.valueOf(reason).replaceAll("\\s+", " ").trim();
            if (r.length() > REASON_MAX) {
                throw new BadRequestException("REASON_TOO_LONG", "정지 사유는 " + REASON_MAX + "자까지입니다.");
            }
            in.reason = r.isEmpty() ? null : r;
            return in;
        }
    }
}
