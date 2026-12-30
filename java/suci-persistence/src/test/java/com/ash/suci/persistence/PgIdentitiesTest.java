// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static com.ash.suci.core.access.PrincipalKind.GROUP;
import static com.ash.suci.core.access.PrincipalKind.USER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.core.identity.AuthSession;
import com.ash.suci.core.identity.IdentityException;
import com.ash.suci.core.identity.UserProfile;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Sign-in on the server: the console asks, the server decides (roles, powers, admin) and keeps the sessions. */
class PgIdentitiesTest {

    static TestDatabase db;
    static PgIdentities ids;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        CallNumber bank = CallNumber.parse("o=Bank");
        new PgDirectory(db.ds).add(bank, NodeType.LIBRARY, "Bank");
        AccessControl ac = new PgAccessControl(db.ds);
        ac.addPrincipal("priya", USER, "Priya Raman");
        ac.addPrincipal("root", USER, "Platform Admin");
        ac.addPrincipal("team", GROUP, "Team");
        Instant past = Instant.now().minusSeconds(60);
        ac.assignRole("priya", "reader", bank, past, "setup");
        ac.assignRole("root", "admin", bank, past, "setup");
        ids = new PgIdentities(db.ds);
        ids.setPassword("priya", "priya-long-password", false);
        ids.setPassword("root", "root-long-password!", true);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    @Test
    void theServerDecidesRolesPowersAndAdmin() {
        UserProfile p = ids.verify("priya", "priya-long-password").orElseThrow();
        assertEquals("Priya Raman", p.displayName());
        assertEquals(List.of("reader"), p.roles());
        assertEquals(List.of("content.read", "edition.compare", "librarian.ask", "shelf.create"), p.powers());
        assertFalse(p.admin());
        UserProfile r = ids.verify("root", "root-long-password!").orElseThrow();
        assertTrue(r.admin(), "admin holds ADMIN-area permissions");
        assertTrue(r.mustChangePassword());
    }

    @Test
    void wrongPasswordsUnknownUsersAndGroupsCannotSignIn() {
        assertTrue(ids.verify("priya", "wrong-password-xx").isEmpty());
        assertTrue(ids.verify("nobody", "priya-long-password").isEmpty());
        assertThrows(IdentityException.class, () -> ids.setPassword("team", "a-long-group-password", false));
    }

    @Test
    void aSessionStandsUntilSignOutOrDeactivation() throws SQLException {
        AuthSession s = ids.openSession("priya", Duration.ofHours(1));
        assertEquals(43, s.id().length(), "256 random bits");
        assertTrue(ids.session(s.id()).isPresent());
        ids.endSession(s.id());
        assertTrue(ids.session(s.id()).isEmpty(), "signed out: on every console");

        AuthSession t = ids.openSession("priya", Duration.ofHours(1));
        try (Connection c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("UPDATE principals SET active = FALSE WHERE principal_id = 'priya'");
            assertTrue(ids.session(t.id()).isEmpty(), "a deactivated user's sessions stop at once");
            st.execute("UPDATE principals SET active = TRUE WHERE principal_id = 'priya'");
        }
    }
}
