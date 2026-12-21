// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.access;

import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.AccessControl;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.Derivation;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.llm.store.Jdbc;
import com.ash.suci.persistence.ReaderSql;
import com.ash.suci.persistence.PgEditions;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * Who may reach what, and why (Sprint 11). The answer is folded by the code that enforces it: {@link AccessControl#derive} gives the Library
 * Card with its lines, and {@link Authority#met} meets it with the people behind an agent. Nothing is cached. Who may ask is
 * {@link AccessExplorerController}'s rule.
 */
@Component
public class AccessExplorer {

    /** A principal's row. {@code active}: at the time asked about (see {@link #principal}). */
    public record Who(String id, String kind, String name, boolean active) {
        boolean group() {
            return "GROUP".equals(kind);
        }
    }

    /**
     * One principal's access and where it comes from.
     *
     * @param people for an agent, the card of each person behind it; else empty
     * @param scope  what is enforced: the card met with those of the people behind it; nothing for an inactive principal
     */
    public record Explained(Who who, Derivation own, Authority.Behind behind, Map<String, Derivation> people, SubtreeScope scope) {

        /** The lines of one effect at or above the node, the shortest way first. */
        static List<Derivation.Line> at(Derivation d, CallNumber node, Effect effect) {
            return d.lines().stream().filter(l -> l.effect() == effect && l.at().contains(node))
                    .sorted((a, b) -> Integer.compare(a.groupPath().size(), b.groupPath().size())).toList();
        }
    }

    private final AccessControl access;
    private final Authority authority;
    private final DataSource ds;

    public AccessExplorer(AccessControl access, Authority authority, DataSource ds) {
        this.access = access;
        this.authority = authority;
        this.ds = ds;
    }

    /**
     * The principal, and whether it was active at the point asked about. Only the last deactivation is recorded, so a leaver was active
     * before it; one with no date is inactive throughout. For now this is exactly what sign-in checks.
     */
    public Optional<Who> principal(String id, AsOf asOf) {
        Instant point = asOf.validAt().isBefore(asOf.knownAt()) ? asOf.validAt() : asOf.knownAt();
        return Jdbc.tx(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT kind, display_name, active OR COALESCE(deactivated_at > ?, FALSE) FROM principals "
                    + "WHERE principal_id = ?")) {
                ps.setObject(1, ts(point));
                ps.setString(2, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(new Who(id, rs.getString(1), rs.getString(2), rs.getBoolean(3))) : Optional.empty();
                }
            }
        });
    }

    public Explained explain(Who who, Permission permission, AsOf asOf) {
        Derivation own = access.derive(who.id(), permission, asOf);
        Authority.Behind behind = authority.behind(who.id());
        Map<String, Derivation> people = new LinkedHashMap<>();
        for (String person : behind.people()) {
            people.put(person, access.derive(person, permission, asOf));
        }
        SubtreeScope scope = Authority.met(own.scope(), behind, person -> people.get(person).scope());
        // a group never signs in, and enforcement follows its memberships whether or not it is marked active
        if (!who.active() && !who.group()) {
            scope = new SubtreeScope(List.of(), List.of());
        }
        return new Explained(who, own, behind, people, scope);
    }

    /** A page of who has the permission at a node. {@code next}: where the next page starts, null at the end. */
    public record Page(List<Explained> holders, String next) {
    }

    /**
     * Those who hold the permission at the node, each decided as {@link #explain} decides it: named by a line, or in {@code group}. One call
     * looks at no more than {@code examine} candidates, so a page may be short, even empty, and still have a next one.
     */
    public Page holders(CallNumber node, Permission permission, AsOf asOf, String group, String after, int limit, int examine) {
        List<String> candidates = access.candidates(node, permission, asOf, group, after, examine + 1);
        List<Explained> out = new ArrayList<>();
        String last = null;
        for (int i = 0; i < candidates.size(); i++) {
            if (i == examine || out.size() == limit) {
                return new Page(out, last);
            }
            last = candidates.get(i);
            Optional<Who> who = principal(last, asOf);
            if (who.isPresent()) {
                Explained e = explain(who.get(), permission, asOf);
                if (e.scope().covers(node)) {
                    out.add(e);
                }
            }
        }
        return new Page(out, null);
    }

    /**
     * Whether readers are shown the Edition at that point ({@code READABLE}, by {@code reader_edition}, which decides it for them), or why
     * not: SHREDDED, QUARANTINED, HELD (on the Hold Shelf), UNPUBLISHED (the Dock had not finished, or it did not exist yet), SUPERSEDED by a
     * newer one, or WINDOW (outside the Edition's or the document's dates).
     */
    public String editionState(PgEditions.Card card, AsOf asOf) {
        return Jdbc.tx(ds, c -> {
            try (PreparedStatement ps = c.prepareStatement("""
                    WITH q AS (SELECT ?::uuid AS card, ?::uuid AS volume, ?::int AS version, ?::timestamptz AS at, ?::timestamptz AS known)
                    SELECT CASE
                      WHEN %s = card THEN 'READABLE'
                      WHEN EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = card AND e.kind = 'SHREDDED' AND e.at <= known) THEN 'SHREDDED'
                      WHEN EXISTS (SELECT 1 FROM edition_events e WHERE e.card_id = card AND e.kind = 'QUARANTINED' AND e.at <= known
                             AND NOT EXISTS (SELECT 1 FROM edition_events r WHERE r.card_id = card AND r.kind = 'RELEASED' AND r.at > e.at AND r.at <= known))
                        THEN 'QUARANTINED'
                      WHEN NOT edition_readable(card, known) THEN CASE WHEN EXISTS (SELECT 1 FROM hold_shelf h WHERE h.card_id = card
                             AND h.held_at <= known AND (h.resolved_at IS NULL OR h.resolved_at > known)) THEN 'HELD' ELSE 'UNPUBLISHED' END
                      WHEN EXISTS (SELECT 1 FROM catalog_cards n WHERE n.volume_node_id = volume AND n.version_num > version AND n.committed_at <= known
                             AND (n.effective_at IS NULL OR n.effective_at <= at) AND edition_readable(n.card_id, known)) THEN 'SUPERSEDED'
                      ELSE 'WINDOW' END FROM q""".formatted(ReaderSql.editionOf("volume", "at", "known")))) {
                ps.setObject(1, card.cardId());
                ps.setObject(2, card.volumeId());
                ps.setInt(3, card.version());
                ps.setObject(4, ts(asOf.validAt()));
                ps.setObject(5, ts(asOf.knownAt()));
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getString(1);
                }
            }
        });
    }

    private static OffsetDateTime ts(Instant t) {
        return t.atOffset(ZoneOffset.UTC);
    }
}
