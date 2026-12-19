// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** Lake protection requirements: the strictest on the path, never loosened over Editions, enforced by the catalogue itself. */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_DB_URL", matches = ".+")
class PgLakeProtectionTest {

    static final CallNumber LIB = CallNumber.parse("o=Bank");
    static final CallNumber WING = CallNumber.parse("ou=Records,o=Bank");
    static final CallNumber STACK = CallNumber.parse("ou=Ledgers,ou=Records,o=Bank");
    static final CallNumber VOL = CallNumber.parse("cn=Ledger,ou=Ledgers,ou=Records,o=Bank");
    static final CallNumber OTHER = CallNumber.parse("cn=Empty,ou=Ledgers,ou=Records,o=Bank");
    static TestDatabase db;
    static PgLakeProtection policies;
    static PgEditions editions;

    @BeforeAll
    static void build() throws SQLException {
        db = TestDatabase.create();
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(LIB, NodeType.LIBRARY, "Bank");
        dir.add(WING, NodeType.WING, "Records");
        dir.add(STACK, NodeType.STACK, "Ledgers");
        dir.add(VOL, NodeType.VOLUME, "Ledger");
        dir.add(OTHER, NodeType.VOLUME, "Empty");
        try (var c = db.ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO signing_keys (key_id, node_id, ml_dsa_public, ed25519_public, provider) VALUES ('sk-test', 'test', '\\x00', '\\x00', 'LOCAL')");
        }
        policies = new PgLakeProtection(db.ds);
        editions = new PgEditions(db.ds);
    }

    @AfterAll
    static void drop() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static PgEditions.Card publish(CallNumber at, String protection, Instant retainUntil) {
        var v = editions.volume(at).orElseThrow();
        return editions.commit(v, n -> new PgEditions.NewCard(UUID.randomUUID(), at + "@" + n, null, null, "a".repeat(64), new byte[] {1, 2},
                "sk-test", "{}", "NONE", null, "delta", "library-x/suci_editions@" + n, "INTERNAL", "urn:g:" + n, "{}", protection, retainUntil,
                "[{\"path\":\"p\",\"bytes\":1,\"sha256\":\"" + "b".repeat(64) + "\"}]"));
    }

    @Test
    void theStrictestRequirementOnThePathHoldsAndTheCatalogueEnforcesIt() {
        assertEquals(PgLakeProtection.Policy.DEFAULT.mode(), policies.at(VOL).mode());
        var first = publish(VOL, "AUDIT_TRAIL", null);
        assertEquals(1, first.chainSeq());
        assertEquals(64, first.chainHash().length());

        policies.set(WING, PgLakeProtection.Mode.OBJECT_LOCK, 2555, "cleo");
        policies.set(STACK, PgLakeProtection.Mode.OBJECT_LOCK, 365, "cleo");          // a shorter one below does not shorten the Wing's
        var p = policies.at(VOL);
        assertEquals(PgLakeProtection.Mode.OBJECT_LOCK, p.mode());
        assertEquals(2555, p.retainDays());
        assertEquals(List.of(WING.toString(), STACK.toString()), p.requiredAt());
        policies.set(STACK, PgLakeProtection.Mode.AUDIT_TRAIL, null, "cleo");          // nor does the audit trail below
        assertEquals(PgLakeProtection.Mode.OBJECT_LOCK, policies.at(VOL).mode());

        // the catalogue refuses an Edition with less than the requirement, whoever writes it
        var refused = assertThrows(IllegalStateException.class, () -> publish(VOL, "AUDIT_TRAIL", null));
        assertTrue(refused.getMessage().contains("needs Object Lock for 2555 days"), refused.getMessage());
        assertThrows(IllegalStateException.class, () -> publish(VOL, "OBJECT_LOCK", Instant.now().plus(Duration.ofDays(30))));
        var locked = publish(VOL, "OBJECT_LOCK", Instant.now().plus(Duration.ofDays(2556)));
        assertEquals(2, locked.chainSeq(), "the refused ones took no place in the chain");
        assertEquals("OBJECT_LOCK", locked.lakeProtection());

        // never loosened over Editions: neither removed, nor shortened, nor turned into the audit trail
        assertThrows(PgLakeProtection.Refused.class, () -> policies.set(WING, null, null, "cleo"));
        assertThrows(PgLakeProtection.Refused.class, () -> policies.set(WING, PgLakeProtection.Mode.OBJECT_LOCK, 30, "cleo"));
        assertThrows(PgLakeProtection.Refused.class, () -> policies.set(WING, PgLakeProtection.Mode.AUDIT_TRAIL, null, "cleo"));
        policies.set(WING, PgLakeProtection.Mode.OBJECT_LOCK, 3650, "cleo");          // lengthened: always allowed
        assertEquals(3650, policies.at(VOL).retainDays());
        assertThrows(PgLakeProtection.Refused.class, () -> policies.set(WING, PgLakeProtection.Mode.OBJECT_LOCK, null, "cleo"));
        assertThrows(PgLakeProtection.Refused.class, () -> policies.set(CallNumber.parse("ou=Nowhere,o=Bank"), PgLakeProtection.Mode.AUDIT_TRAIL, null, "cleo"));
    }

    @Test
    void whereNoEditionIsYetARequirementMayBeTakenBack() {
        CallNumber wing = CallNumber.parse("ou=Drafts,o=Bank");
        new PgDirectory(db.ds).add(wing, NodeType.WING, "Drafts");
        policies.set(wing, PgLakeProtection.Mode.OBJECT_LOCK, 10, "cleo");
        policies.set(wing, null, null, "cleo");
        assertEquals(PgLakeProtection.Mode.AUDIT_TRAIL, policies.at(wing).mode());
    }
}
