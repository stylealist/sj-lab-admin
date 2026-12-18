package com.sjlab.admin.auth;

/**
 * 로그인 서버({@code GET /auth/me})가 확인해 준 계정.
 *
 * @param username           로그인 계정명
 * @param organizationAdmin  로그인할 때 QFieldCloud 조직(Organization)에서 admin 역할이었는지({@code qfc_org_admin})
 */
public record AuthUser(String username, boolean organizationAdmin) {
}
