// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.models;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.persistence.Database;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.SchemaFile;
import com.ash.suci.persistence.epoch.NowAccess;
import com.ash.suci.persistence.epoch.PgEpochClock;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * The model gate and a card's usages (S14, Fable B2): Tier 3 opens only for an APPROVED LLM card that may extract (one that lists no usages,
 * or lists EXTRACT). A card approved for the Librarian only never opens Tier 3 nor sets its language hold; the Librarian's own check asks for
 * ANSWER.
 */
class ModelGateUsageTest {

    static String admin, user, pw, name, url;
    static HikariDataSource ds;
    static PgEpochClock clock;
    static ModelGate gate;
    static final String ANSWER_ONLY = "a".repeat(64), BOTH = "b".repeat(64), OLD = "c".repeat(64);

    @BeforeAll
    static void up() throws Exception {
        admin = System.getenv("SUCI_TEST_DB_URL");
        Assumptions.assumeTrue(admin != null, "SUCI_TEST_DB_URL is not set: database tests skipped");
        user = System.getenv().getOrDefault("SUCI_TEST_DB_USER", "postgres");
        pw = System.getenv().getOrDefault("SUCI_TEST_DB_PASSWORD", "");
        name = "suci_gate_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE " + name);
        }
        url = admin.replaceFirst("/[^/?]*(\\?|$)", "/" + name + "$1");
        try (Connection c = DriverManager.getConnection(url, user, pw)) {
            SchemaFile.build(c);
        }
        ds = Database.open(new SuciConfig.Database(url, user, pw, 2), "gate-test");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO principals (principal_id, kind, display_name) VALUES ('m1', 'USER', 'Maker'), ('c1', 'USER', 'Checker')");
            st.execute("INSERT INTO admin_changes (change_id, kind, payload, proposed_by, reason) VALUES ('00000000-0000-4000-8000-0000000000c1', "
                    + "'model.card.approve', '{}', 'm1', 'test')");
            card(st, "answer-only", ANSWER_ONLY, "ARRAY['ANSWER']", "1");
            card(st, "both", BOTH, "ARRAY['EXTRACT', 'ANSWER']", "2");
            card(st, "old", OLD, "NULL", "3");
        }
        clock = new PgEpochClock(ds, () -> {
            Properties p = new Properties();
            p.setProperty("user", user);
            p.setProperty("password", pw);
            p.setProperty("currentSchema", "suci");
            p.setProperty("ApplicationName", "suci-epochs-gate-test");
            return DriverManager.getConnection(url, p);
        }).start();
        gate = new ModelGate(ds, new MockEnvironment().withProperty(ModelGate.ENFORCE, "true"),
                new NowAccess(new PgAccessControl(ds), ds, clock, 100));
    }

    static void card(Statement st, String model, String sha, String usages, String n) throws Exception {
        st.execute("INSERT INTO model_cards (model, version, kind, lock_entry, lock_entry_sha256, model_sha256, intended_use, out_of_scope_use, limits, "
                + "training_data, risk_tier, owner, monitoring, human_oversight, card, card_sha256, created_by, languages, usages, state, proposed_by, "
                + "proposed_at, approved_by, approved_at, approve_change_id) VALUES ('" + model + "', 1, 'LLM', '{}', repeat('a', 64), '" + sha + "', 'i', "
                + "'o', 'l', 't', 'LOW', 'm1', 'm', 'h', '{}', repeat('" + n + "', 64), 'm1', ARRAY['en'], " + usages + ", 'APPROVED', 'm1', now(), 'c1', "
                + "now(), '00000000-0000-4000-8000-0000000000c1')");
    }

    @AfterAll
    static void down() throws Exception {
        if (clock != null) {
            clock.close();
        }
        if (ds != null) {
            ds.close();
        }
        if (name != null) {
            try (Connection c = DriverManager.getConnection(admin, user, pw); Statement st = c.createStatement()) {
                st.execute("DROP DATABASE IF EXISTS " + name + " WITH (FORCE)");
            }
        }
    }

    @Test
    void aCardApprovedForTheLibrarianOnlyNeverOpensTier3() {
        assertEquals(Optional.empty(), gate.card("LLM", ANSWER_ONLY), "Tier 3 needs a card that may extract");
        assertNull(gate.of(ANSWER_ONLY).cardId());
        assertEquals(Optional.empty(), gate.languages(ANSWER_ONLY), "nor does it set Tier 3's language hold");
        assertThrows(ModelHeld.class, () -> gate.require("LLM", ANSWER_ONLY, "Tier 3 model"));
        assertTrue(gate.card("LLM", ANSWER_ONLY, ModelGate.ANSWER).isPresent(), "it opens the Librarian");
    }

    @Test
    void aCardThatExtractsOpensTier3AndOnlyAnAnswerCardOpensTheLibrarian() {
        assertTrue(gate.card("LLM", BOTH).isPresent());
        assertTrue(gate.card("LLM", BOTH, ModelGate.ANSWER).isPresent());
        assertTrue(gate.card("LLM", OLD).isPresent(), "a card that lists no usages extracts, as before S14");
        assertFalse(gate.card("LLM", OLD, ModelGate.ANSWER).isPresent(), "and never answers");
        assertThrows(IllegalArgumentException.class, () -> gate.card("LLM", OLD, "CHAT"));
    }
}
