// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.diff.Cause;
import com.ash.suci.diff.DiffItem;
import com.ash.suci.diff.ItemKind;
import com.ash.suci.diff.Ref;
import com.ash.suci.diff.Section;
import com.ash.suci.persistence.PgCluster;
import com.ash.suci.persistence.PgDirectory;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The boundary rule and system-admin (S16 review ruling): an administrator's reach is privileged, not a duty to curate, so a holder of
 * {@code system-admin} never counts as the curator of a dependent with no owner. One run, three dependents quoting the changed figure:
 * <ol>
 * <li>(a) no owner, and the administrator is the only curator there who reads the source: withheld, with no row and no audit line;</li>
 * <li>(b) no owner, the administrator and an ordinary curator who reads the source: it counts, for content.curate;</li>
 * <li>(c) the administrator named as the owner: it counts, for them.</li>
 * </ol>
 */
class RippleAdminBoundaryTest {

    static final CallNumber ADM = CallNumber.parse("ou=Adm,o=Bank"), ONLY = CallNumber.parse("ou=Only,ou=Adm,o=Bank"),
            BOTH = CallNumber.parse("ou=Both,ou=Adm,o=Bank");

    static RippleTestDatabase db;
    static RippleWorld w;
    static RippleMatcher matcher;

    @BeforeAll
    static void setUp() throws SQLException {
        db = RippleTestDatabase.create();
        w = new RippleWorld(db.ds);
        PgCluster cluster = new PgCluster(db.ds);
        cluster.join("m1", "a1", "t");
        matcher = new RippleMatcher(db.ds, cluster, "m1", Duration.ofMinutes(5), new PgDependents(), new PgBoundary(w.access)::forRun,
                new PgVolumeOwners(db.ds, "m1"));
        PgDirectory dir = new PgDirectory(db.ds);
        dir.add(ADM, NodeType.WING, "Adm");
        dir.add(ONLY, NodeType.STACK, "Only");
        dir.add(BOTH, NodeType.STACK, "Both");
        w.exec("INSERT INTO principals (principal_id, kind, display_name) VALUES ('sam', 'USER', 'Sam'), ('cura', 'USER', 'Cura')");
        // sam administers the whole installation: every permission at every node, content included
        w.exec("INSERT INTO role_assignments (principal_id, role_id, scope_path, valid_from, granted_by) VALUES ('sam', 'system-admin', '', "
                + "'2020-01-01T00:00:00Z', 'test')");
        w.grant(BOTH, "cura", Permission.CURATE);
        w.grant(RippleWorld.RISK, "cura", Permission.READ);
    }

    @AfterAll
    static void tearDown() throws SQLException {
        if (db != null) {
            db.close();
        }
    }

    static UUID quoting(CallNumber vol) throws SQLException {
        UUID card = w.card(vol, 1);
        w.fact(card, 1, 0, RippleWorld.VAR, null, "77", "EUR");
        w.publish(card);
        return card;
    }

    @Test
    void anAdministratorIsNoCuratorForTheBoundaryButCountsAsANamedOwner() throws SQLException {
        assertTrue(w.access.holders("system-admin", com.ash.suci.core.access.AsOf.now()).contains("sam"));
        CallNumber a = w.volume(ONLY, "A"), b = w.volume(BOTH, "B"), c = w.volume(ONLY, "C");
        UUID aCard = quoting(a), bCard = quoting(b), cCard = quoting(c);
        w.owner(c, "sam", null);
        CallNumber pol = w.volume(RippleWorld.POLS, "AdminCase");
        UUID p1 = w.card(pol, 1);
        w.fact(p1, 1, 0, RippleWorld.VAR, null, "77", "EUR");
        w.publish(p1);
        UUID p2 = w.card(pol, 2);
        w.fact(p2, 1, 0, RippleWorld.VAR, null, "78", "EUR");
        w.chunked(p2);
        w.diff(pol, p1, p2, List.of(new DiffItem(Section.NUMBERS, 0, ItemKind.CHANGED, Cause.CONTENT, new Ref.Fact(1, 0), new Ref.Fact(1, 0), null)));
        w.publish(p2);
        RippleMatcher.Follow f = matcher.follow();
        assertTrue(f.holder(), "the matcher holds its lease");
        RippleRun run;
        try (Connection conn = db.ds.getConnection()) {
            run = RippleRuns.byCard(conn, p2);
        }
        assertNotNull(run);
        long work = w.count("SELECT work_id FROM work_queue WHERE kind = 'ripple.run' AND payload ->> 'runId' = '" + run.run() + "'");
        matcher.work(new RippleMatcher.Claim(work, run.run().toString(), 1));
        try (Connection conn = db.ds.getConnection()) {
            run = RippleRuns.byCard(conn, p2);
        }
        assertEquals(RunState.DONE, run.state());

        // (a) withheld: one, and nothing written about it
        assertEquals(1, run.withheld(), "only the dependent whose one reading curator is the administrator");
        UUID aNode = w.node(a);
        assertEquals(0, w.count("SELECT count(*) FROM tasks WHERE node_id = '" + aNode + "' OR dependent_card = '" + aCard + "'"), "no row");
        assertEquals(0, w.count("SELECT count(*) FROM audit_log WHERE coalesce(target, '') IN ('" + aNode + "', '" + aCard + "') OR coalesce(detail::text, '') LIKE '%"
                + aNode + "%' OR coalesce(detail::text, '') LIKE '%" + aCard + "%'"), "no audit line names it");
        // (b) an ordinary curator who reads the source: counts, for content.curate
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE dependent_card = '" + bCard + "' AND by_permission = 'content.curate' "
                + "AND assignee_principal IS NULL AND assignee_group IS NULL"));
        // (c) the administrator named as the owner: counts, for them
        assertEquals(1, w.count("SELECT count(*) FROM tasks WHERE dependent_card = '" + cCard + "' AND assignee_principal = 'sam'"));
        assertEquals(2, w.count("SELECT count(*) FROM tasks WHERE source_card = '" + p2 + "'"));
    }
}
