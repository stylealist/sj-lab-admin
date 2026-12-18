package com.sjlab.admin.auth;

import com.sjlab.admin.controller.AdminController;
import org.springframework.stereotype.Component;

/**
 * 관리자 페이지 접근 권한 판정.
 *
 * <p>QFieldCloud 의 조직(Organization)에서 {@code admin} 역할을 가진 계정(조직 소유자 포함)만 관리자다.
 * 판정 값은 로그인 서버가 로그인할 때 QFieldCloud 에 물어 출입증(JWT)에 서명해 담고 {@code /auth/me} 로
 * 알려 준다({@code qfc_org_admin}). 그래서 이 서비스에는 계정 목록 설정이 없다(2026-12-18 전에는
 * 쿠버네티스 Secret 의 {@code ADMIN_USERNAMES} 목록으로 정했다).
 */
@Component
public class AdminAccessGuard {

    public boolean isAdmin(AuthUser user) {
        return user != null && user.organizationAdmin();
    }

    /** 관리자 권한이 없으면 403 예외를 던진다. */
    public void requireAdmin(AuthUser user) {
        if (!isAdmin(user)) {
            throw new AdminController.ForbiddenException(
                    "FORBIDDEN",
                    "QFieldCloud 조직에서 admin 역할인 계정만 들어올 수 있습니다. "
                            + "역할을 받은 뒤라면 로그아웃 후 다시 로그인해 주세요.");
        }
    }
}
