package com.sjlab.admin.auth;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sjlab.admin.controller.AdminController;
import org.junit.jupiter.api.Test;

class AdminAccessGuardTest {

    @Test
    void emptyConfigBlocksEveryoneWithNotConfiguredCode() {
        AdminAccessGuard guard = new AdminAccessGuard("  ");
        assertFalse(guard.isConfigured());
        assertFalse(guard.isAdmin("admin"));

        AdminController.ForbiddenException ex =
                assertThrows(AdminController.ForbiddenException.class, () -> guard.requireAdmin("admin"));
        assertEquals("ADMIN_NOT_CONFIGURED", ex.code);
    }

    @Test
    void matchesTrimmedAndCaseInsensitiveUsernames() {
        AdminAccessGuard guard = new AdminAccessGuard(" Admin , sjlee , ");
        assertTrue(guard.isConfigured());
        assertTrue(guard.isAdmin("admin"));
        assertTrue(guard.isAdmin("SJLEE"));
        assertFalse(guard.isAdmin("demo"));

        assertDoesNotThrow(() -> guard.requireAdmin("admin"));

        AdminController.ForbiddenException ex =
                assertThrows(AdminController.ForbiddenException.class, () -> guard.requireAdmin("demo"));
        assertEquals("FORBIDDEN", ex.code);
    }
}
