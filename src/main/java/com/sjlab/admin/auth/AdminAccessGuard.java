package com.sjlab.admin.auth;

import com.sjlab.admin.controller.AdminController;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 관리자 페이지 접근 권한 판정.
 *
 * <p>환경변수 {@code ADMIN_USERNAMES} (쉼표 구분)에 등록된 계정만 관리자 API 에 접근할 수 있다.
 * 목록이 비어 있으면 보안을 위해 모든 계정을 차단({@code ADMIN_NOT_CONFIGURED})한다.
 */
@Component
public class AdminAccessGuard {

    private final Set<String> allowedUsernames;

    public AdminAccessGuard(@Value("${admin.access.usernames:}") String rawUsernames) {
        this.allowedUsernames = parseUsernames(rawUsernames);
    }

    public boolean isConfigured() {
        return !allowedUsernames.isEmpty();
    }

    public boolean isAdmin(String username) {
        if (!StringUtils.hasText(username) || allowedUsernames.isEmpty()) {
            return false;
        }
        return allowedUsernames.contains(normalize(username));
    }

    /** 관리자 권한이 없으면 403 예외를 던진다. */
    public void requireAdmin(String username) {
        if (allowedUsernames.isEmpty()) {
            throw new AdminController.ForbiddenException(
                    "ADMIN_NOT_CONFIGURED",
                    "관리자 계정이 설정되지 않았습니다. 서버 환경변수 ADMIN_USERNAMES 를 확인해 주세요.");
        }
        if (!isAdmin(username)) {
            throw new AdminController.ForbiddenException(
                    "FORBIDDEN",
                    "관리자 권한이 없는 계정입니다. 허용된 운영자 계정으로 로그인해 주세요.");
        }
    }

    static Set<String> parseUsernames(String raw) {
        if (!StringUtils.hasText(raw)) {
            return Collections.emptySet();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String token : raw.split(",")) {
            String normalized = normalize(token);
            if (!normalized.isEmpty()) {
                result.add(normalized);
            }
        }
        return Collections.unmodifiableSet(result);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }
}
