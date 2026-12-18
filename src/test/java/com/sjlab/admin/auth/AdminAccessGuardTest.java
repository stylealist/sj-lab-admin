package com.sjlab.admin.auth;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sjlab.admin.controller.AdminController;
import org.junit.jupiter.api.Test;

/** QFieldCloud 조직 admin 인 계정만 통과하는지 확인한다. */
class AdminAccessGuardTest {

    private final AdminAccessGuard guard = new AdminAccessGuard();

    @Test
    void organizationAdminPasses() {
        AuthUser admin = new AuthUser("owner", true);
        assertTrue(guard.isAdmin(admin));
        assertDoesNotThrow(() -> guard.requireAdmin(admin));
    }

    @Test
    void othersAreForbidden() {
        AuthUser member = new AuthUser("member", false);
        assertFalse(guard.isAdmin(member));
        assertFalse(guard.isAdmin(null));

        AdminController.ForbiddenException ex =
                assertThrows(AdminController.ForbiddenException.class, () -> guard.requireAdmin(member));
        assertEquals("FORBIDDEN", ex.code);
    }
}
