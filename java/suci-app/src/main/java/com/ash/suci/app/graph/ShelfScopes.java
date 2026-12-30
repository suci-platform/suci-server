// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.graph;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.config.SuciConfig;
import com.ash.suci.core.epoch.EpochClock.Reading;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.shelves.MembershipSql;
import com.ash.suci.shelves.NodeScope;
import com.ash.suci.shelves.PgShelves;
import com.ash.suci.shelves.PgTypeExpander;
import com.ash.suci.shelves.ShelfException;
import com.ash.suci.shelves.Viewer;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * A Shelf as a scope (S13 §4, Tier C, and {@code shelf=} on facts and search): a Shelf is a selector, never a grant. What a reader gets is
 * their own scope ({@link GraphScopes.Reader}, already met with every person behind an agent) cut to the members they see at the read's
 * (validAt, knownAt), by the one membership text ({@link MembershipSql#cards}). Nothing here counts members: the scope is SQL the read
 * embeds, and the only list made (search's documents) is of members the reader sees.
 *
 * <p>A Shelf the reader cannot see, and one that does not exist, expired or was retired, answer the same 404 in the same steps
 * ({@link PgShelves#resolve}, which also writes the {@code shelf.resolve} audit line, ALLOWED or DENIED). Thread-safe: it holds no state of
 * its own beyond its collaborators.
 */
@Component
public class ShelfScopes {

    /** The settings search's lanes run under ({@code PlanGuard.SETTINGS}), {@code SET LOCAL}: they end with the transaction. */
    static final String GUARD = "SET LOCAL plan_cache_mode = force_custom_plan; SET LOCAL enable_seqscan = off; SET LOCAL enable_hashjoin = off; "
            + "SET LOCAL enable_mergejoin = off; SET LOCAL enable_material = off; SET LOCAL max_parallel_workers_per_gather = 0";

    private static final Pattern ID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final Authority authority;
    private final DataSource ds;
    private final PgShelves shelves;

    public ShelfScopes(Authority authority, DataSource ds, SuciConfig config) {
        this.authority = authority;
        this.ds = ds;
        // only resolve is used here, which compiles no rule: the type expander is never asked
        this.shelves = new PgShelves(ds, config.node().id(), new PgTypeExpander(ds));
    }

    /**
     * A Shelf named by a request: its id, or its name {@code urn:focus:<shelfId>}; null when none is named. Anything else is refused with one
     * sentence, which never says whether such a Shelf exists.
     */
    public static UUID parse(String field, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String t = text.strip();
        if (t.startsWith(GraphScope.Rule.Shelf.FOCUS)) {
            t = t.substring(GraphScope.Rule.Shelf.FOCUS.length());
        }
        if (!ID.matcher(t).matches()) {
            throw new SuciException(ErrorCode.BAD_REQUEST, field + " is a shelf id, or urn:focus:<shelfId>.");
        }
        return UUID.fromString(t.toLowerCase(Locale.ROOT));
    }

    /** The one Shelf several fields of a request name (each null when not given); naming two different Shelves is refused. */
    public static UUID one(UUID... named) {
        UUID out = null;
        for (UUID u : named) {
            if (u != null && out != null && !out.equals(u)) {
                throw new SuciException(ErrorCode.BAD_REQUEST, "A query reads one shelf: name the same shelf in shelf, graphs and FROM.");
            }
            out = u == null ? out : u;
        }
        return out;
    }

    /**
     * The Shelf as it stands for this reader at (validAt, knownAt): its version then and the SQL of the member Editions they see (null when
     * it can have none). The 404 is a {@link SuciException} with the Shelves sentence.
     */
    public GraphScope.Rule.Shelf selector(String who, GraphScopes.Reader reader, UUID shelf, Instant validAt, Instant knownAt) {
        return resolve(who, reader, shelf, validAt, knownAt).selector();
    }

    /** A Shelf resolved for a reader: the graph selector, and the SQL of the member documents a search reads ({@link MembershipSql#documents}). */
    public record Resolved(GraphScope.Rule.Shelf selector, String documents) {
    }

    /**
     * {@link #selector}, with the member documents search reads: one resolution, one audit line. Whether the Shelf is there is decided by the
     * reader's scope now (S14 §5: the Shelf itself must be visible now); its members are cut to the reader's own scope for the read
     * ({@code reader}'s rule: as of a time, their scope then met with their scope now).
     */
    public Resolved resolve(String who, GraphScopes.Reader reader, UUID shelf, Instant validAt, Instant knownAt) {
        Viewer v = viewer(who, reader);
        MembershipSql.Target t;
        try {
            t = shelves.resolve(v, shelf, validAt, knownAt);
        } catch (ShelfException e) {
            throw new SuciException(e.kind() == ShelfException.Kind.NOT_FOUND ? ErrorCode.NOT_FOUND : ErrorCode.BAD_REQUEST, e.getMessage());
        }
        NodeScope members = memberScope(who, reader);
        return new Resolved(new GraphScope.Rule.Shelf(shelf, t.version(), MembershipSql.cards(t, members, v.curate(), validAt, knownAt)),
                MembershipSql.documents(t, members, v.curate(), validAt, knownAt));
    }

    /** The scope a Shelf's members are cut to for this read: the reader's own rule (met with every person behind an agent). */
    static NodeScope memberScope(String who, GraphScopes.Reader reader) {
        if (reader.blocked() || reader.rule().isEmpty()) {
            return NodeScope.NONE;
        }
        return NodeScope.of(reader.rule().get().allowed(), reader.rule().get().denied());
    }

    /**
     * The member Volumes a search reads ({@code shelf=} on search): those the reader sees whose member Edition is the one they see now (a pin
     * to an earlier Edition is not searched: search reads the Edition each reader sees), inside {@code nodes}, in path order, at most
     * {@code most + 1} (more is the caller's refusal). The count is of the reader's own visible members only.
     */
    public List<CallNumber> volumes(Resolved shelf, SubtreeScope nodes, int most) {
        if (shelf.documents() == null || nodes.allowed().isEmpty()) {
            return new ArrayList<>();
        }
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            c.setReadOnly(true);
            try {
                return volumes(c, shelf.documents(), nodes, most);
            } finally {
                c.rollback();
                c.setReadOnly(false);
                c.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("the shelf's members could not be read", e);
        }
    }

    /** {@link #volumes(Resolved, SubtreeScope, int)} on the caller's connection, from {@link MembershipSql#documents}. */
    public static List<CallNumber> volumes(Connection c, String documents, SubtreeScope nodes, int most) throws SQLException {
        List<CallNumber> out = new ArrayList<>();
        try (Statement st = c.createStatement()) {
            // search's plan guard (S11 §7), for this transaction only: a plan chosen from statistics is chosen partly from hidden rows (the
            // Directory's hidden nodes, other Shelves' members), and its time would follow them; by key, serially, planned for these values
            st.execute(GUARD);
        }
        String sql = "SELECT d.call_number FROM (" + documents + ") d ORDER BY d.ltree_path";
        try (Statement ps = c.createStatement()) {
            try (ResultSet rs = ps.executeQuery(sql)) {
                while (rs.next()) {
                    CallNumber cn = CallNumber.parse(rs.getString(1));
                    if (nodes.covers(cn)) {
                        out.add(cn);
                        if (out.size() > most) {
                            break;
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * The reader as Shelves needs to know them: their READ scope now (met with every person behind an agent), which decides whether a Shelf
     * is there for them; their CURATE scope (for pins to earlier Editions); and whether they read the audit. An agent with anyone behind it
     * gone holds nothing. The members of a read are cut to {@link #memberScope} instead, which as of a time is narrower.
     */
    Viewer viewer(String who, GraphScopes.Reader reader) {
        Viewer.Permits permits = (perm, node) -> node == null ? authority.power(who, perm) : authority.holds(who, perm, node);
        if (authority.standIn(who)) {
            return Viewer.person(who, NodeScope.ALL, NodeScope.ALL, true, permits);
        }
        Reading r = authority.read();
        Authority.Behind behind = authority.behind(r, who);
        SubtreeScope now = reader.blocked() ? new SubtreeScope(List.of(), List.of()) : authority.scopeNow(r, who, Permission.READ);
        NodeScope read = now.allowed().isEmpty() ? NodeScope.NONE : NodeScope.of(now.allowed(), now.denied());
        SubtreeScope curate = reader.blocked() ? new SubtreeScope(List.of(), List.of()) : authority.scopeNow(r, who, Permission.CURATE);
        boolean auditor = authority.power(who, "audit.read");
        List<String> people = reader.blocked() ? List.of() : reader.behind();
        return new Viewer(who, behind.agent(), people, read, NodeScope.of(curate.allowed(), curate.denied()), auditor, permits);
    }
}
