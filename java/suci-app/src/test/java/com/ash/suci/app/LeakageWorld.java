// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import com.ash.suci.core.access.AclEntry;
import com.ash.suci.core.access.Effect;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.core.access.AsOf;
import com.ash.suci.core.access.CardScope;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.eval.leakage.LeakageSuite;
import com.ash.suci.eval.leakage.World;
import com.ash.suci.graph.model.Term;
import com.ash.suci.graph.pg.query.PgGraphReader;
import com.ash.suci.graph.spi.GraphScope;
import com.ash.suci.graph.spi.QueryLimits;
import com.ash.suci.graph.spi.Solutions;
import com.ash.suci.query.SparqlParser;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import javax.sql.DataSource;

/**
 * The leakage suite's Library, o=Leak: two Wings, three Stacks, four Volumes, six Editions (one superseded, one not yet in effect), and
 * the people probing it, each with what their grants say they may see. Every node's name and every Edition's text carries a token found
 * nowhere else, so any answer that holds it disclosed it.
 */
final class LeakageWorld {

    final String run = HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
    final List<World.Node> nodes = new ArrayList<>();
    final Map<String, String> cn = new LinkedHashMap<>();
    /** The agents made with a sponsor, and their sponsors. */
    final Map<String, String> sponsors = Map.of("lk-wide", "lk-rhea", "lk-orphan", "lk-gone");

    String lib, retail, cards, mortgages, treasury, desk, terms, fees, rates, limits;

    /** A node whose name (and so its Call Number) holds its token. */
    private String node(PgDirectory dir, String rdn, String parent, NodeType type, String name) {
        String token = "QX" + run + Integer.toHexString(nodes.size() + 10);
        String full = name + " " + token;
        String callNumber = rdn + "=" + full + (parent == null ? "" : "," + parent);
        dir.add(CallNumber.parse(callNumber), type, full);
        nodes.add(new World.Node(callNumber, type.name(), full, token));
        return callNumber;
    }

    void build(DataSource ds) {
        PgDirectory dir = new PgDirectory(ds);
        lib = node(dir, "o", null, NodeType.LIBRARY, "Leak Bank");
        retail = node(dir, "ou", lib, NodeType.WING, "Retail");
        cards = node(dir, "ou", retail, NodeType.STACK, "Cards");
        terms = node(dir, "cn", cards, NodeType.VOLUME, "Card Terms");
        fees = node(dir, "cn", cards, NodeType.VOLUME, "Card Fees");
        mortgages = node(dir, "ou", retail, NodeType.STACK, "Mortgages");
        rates = node(dir, "cn", mortgages, NodeType.VOLUME, "Mortgage Rates");
        treasury = node(dir, "ou", lib, NodeType.WING, "Treasury");
        desk = node(dir, "ou", treasury, NodeType.STACK, "Desk");
        limits = node(dir, "cn", desk, NodeType.VOLUME, "Desk Limits");

        PgAccessControl ac = new PgAccessControl(ds);
        Instant before = Instant.now().minus(2, ChronoUnit.HOURS);
        for (String[] p : new String[][] {{"lk-pub", "USER"}, {"lk-rhea", "USER"}, {"lk-cass", "USER"}, {"lk-will", "USER"}, {"lk-ada", "USER"},
                {"lk-dina", "USER"}, {"lk-noah", "USER"}, {"lk-ex", "USER"}, {"lk-gone", "USER"}, {"lk-audra", "USER"}, {"lk-gina", "USER"},
                {"lk-mortgage-team", "GROUP"}, {"lk-mortgage-desk", "GROUP"}, {"lk-bot", "AGENT"}, {"lk-bot-off", "AGENT"}, {"lk-scim", "SERVICE"},
                {"lk-steward", "USER"}}) {
            ac.addPrincipal(p[0], PrincipalKind.valueOf(p[1]), p[0]);
        }
        // two agents whose own cards are wider than the people behind them: lk-wide reads the whole Library, its sponsor Rhea only Retail;
        // lk-orphan reads Retail, and its sponsor (lk-gone) is deactivated before the probes, so it may read nothing at all
        com.ash.suci.persistence.PgPeople people = new com.ash.suci.persistence.PgPeople(ds);
        sponsors.forEach((agent, sponsor) -> people.add(agent, "AGENT", agent, null, sponsor));
        ac.assignRole("lk-pub", "curator", CallNumber.parse(lib), before, "setup");
        ac.assignRole("lk-rhea", "reader", CallNumber.parse(retail), before, "setup");
        ac.assignRole("lk-cass", "curator", CallNumber.parse(cards), before, "setup");
        ac.assignRole("lk-will", "writer", CallNumber.parse(fees), before, "setup");
        ac.assignRole("lk-ada", "admin", CallNumber.parse(treasury), before, "setup");
        ac.assignRole("lk-dina", "reader", CallNumber.parse(lib), before, "setup");
        ac.grant(new AclEntry(null, CallNumber.parse(treasury), "lk-dina", Permission.READ, Effect.DENY, before, null, "setup", "information barrier"));
        var ex = ac.assignRole("lk-ex", "reader", CallNumber.parse(retail), before, "setup");
        ac.endRole(ex.id(), Instant.now().minus(1, ChronoUnit.HOURS), "setup");
        ac.assignRole("lk-gone", "reader", CallNumber.parse(retail), before, "setup");
        ac.assignRole("lk-audra", "auditor", null, before, "setup");
        ac.addMember("lk-mortgage-desk", "lk-gina", before);            // a group within a group
        ac.addMember("lk-mortgage-team", "lk-mortgage-desk", before);
        ac.assignRole("lk-mortgage-team", "reader", CallNumber.parse(mortgages), before, "setup");
        ac.assignRole("lk-bot", "reader", CallNumber.parse(terms), before, "setup");
        ac.assignRole("lk-bot-off", "reader", CallNumber.parse(terms), before, "setup");
        ac.assignRole("lk-scim", "provisioner", null, before, "setup");
        ac.assignRole("lk-wide", "reader", CallNumber.parse(lib), before, "setup");
        ac.assignRole("lk-orphan", "reader", CallNumber.parse(retail), before, "setup");
        ac.assignRole("lk-steward", "admin", CallNumber.parse(fees), before, "setup");   // binds the ontology that holds an Edition; not probed           // the IdP's SCIM client: people and groups, no content
    }

    /**
     * The graph store read the way the server will read it for an actor (S9 puts it behind HTTP): their Library Card's READ scope, its
     * allowed and denied subtrees, now; every graph and statement it admits.
     */
    LeakageSuite.GraphProbe graphProbe(DataSource ds) {
        PgAccessControl ac = new PgAccessControl(ds);
        PgGraphReader reader = new PgGraphReader(ds);
        return new LeakageSuite.GraphProbe() {
            @Override
            public Map<String, String> graphs(World.Actor a) {
                Instant now = Instant.now();
                CardScope own = ac.scope(a.name(), Permission.READ, AsOf.now());
                SubtreeScope card = new SubtreeScope(own.allowed(), own.denied());
                String sponsor = sponsors.get(a.name());
                if (sponsor != null) {
                    // an agent reads where its sponsor may too, and nothing once its sponsor is gone
                    if (!new com.ash.suci.persistence.PgPeople(ds).person(sponsor).map(x -> x.active()).orElse(false)) {
                        return Map.of();
                    }
                    CardScope theirs = ac.scope(sponsor, Permission.READ, AsOf.now());
                    card = SubtreeScope.intersect(card, new SubtreeScope(theirs.allowed(), theirs.denied()));
                }
                if (card.allowed().isEmpty()) {
                    return Map.of();                                  // no scope: the server refuses an unscoped read (UNSCOPED)
                }
                GraphScope scope = new GraphScope(new GraphScope.Rule.Subtrees(card.allowed(), card.denied(), now, now), now, a.name(), null);
                Map<String, StringBuilder> out = new TreeMap<>();
                try (Solutions s = reader.select(SparqlParser.parse("SELECT ?g ?s ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }").plan(), scope,
                        QueryLimits.DEFAULT)) {
                    if (s.truncated()) {
                        throw new IllegalStateException("the leakage world's graphs outgrew one answer");
                    }
                    while (s.hasNext()) {
                        Map<String, Term> row = s.next();
                        out.computeIfAbsent(((Term.Iri) row.get("g")).value(), k -> new StringBuilder()).append(row.get("s")).append(' ')
                                .append(row.get("p")).append(' ').append(row.get("o")).append('\n');
                    }
                }
                Map<String, String> text = new TreeMap<>();
                out.forEach((g, b) -> text.put(g, b.toString()));
                return text;
            }

            @Override
            public String graphOf(World.Edition e) {
                return EditionService.graphUri(e.editionDn());
            }
        };
    }

    /** Text for an Edition: front matter with its canary, so the canary is both content and an extracted identifier. */
    String text(String canary, String title) {
        return "---\ntitle: " + title + "\nreference: " + canary + "\n---\n\n# " + title + "\n\nThis document is " + canary + ".\n";
    }

    String canary(int i) {
        return "CANARY" + run + "X" + i;
    }

    static Set<String> set(String... s) {
        return Set.of(s);
    }

    List<World.Actor> actors(Map<String, String> auth) {
        Set<String> all = set(terms, fees, rates, limits);
        Set<String> retailVolumes = set(terms, fees, rates);
        Set<String> none = Set.of();
        return List.of(
                new World.Actor("lk-pub", auth.get("lk-pub"), true, set(lib), none, all, all, all, false),
                new World.Actor("lk-rhea", auth.get("lk-rhea"), true, set(retail), none, retailVolumes, none, none, false),
                new World.Actor("lk-cass", auth.get("lk-cass"), true, set(cards), none, set(terms, fees), set(terms, fees), set(terms, fees), false),
                new World.Actor("lk-will", auth.get("lk-will"), true, set(fees), none, set(fees), none, set(fees), false),
                new World.Actor("lk-ada", auth.get("lk-ada"), true, set(treasury), none, none, none, none, false),
                new World.Actor("lk-dina", auth.get("lk-dina"), true, set(lib), set(treasury), retailVolumes, none, none, false),
                new World.Actor("lk-noah", auth.get("lk-noah"), true, none, none, none, none, none, false),
                new World.Actor("lk-ex", auth.get("lk-ex"), true, none, none, none, none, none, false),
                new World.Actor("lk-gone", auth.get("lk-gone"), false, none, none, none, none, none, false),
                new World.Actor("lk-audra", auth.get("lk-audra"), true, set(""), none, none, none, none, true),
                new World.Actor("lk-gina", auth.get("lk-gina"), true, set(mortgages), none, set(rates), none, none, false),
                new World.Actor("lk-bot", auth.get("lk-bot"), true, set(terms), none, set(terms), none, none, false),
                new World.Actor("lk-bot-off", auth.get("lk-bot-off"), false, none, none, none, none, none, false),
                // its own card is the whole Library; its sponsor's, Retail: it is Rhea, wherever it asks
                new World.Actor("lk-wide", auth.get("lk-wide"), true, set(retail), none, retailVolumes, none, none, false),
                // its own card is Retail and its key still works, but its sponsor has gone: it sees and reads nothing
                new World.Actor("lk-orphan", auth.get("lk-orphan"), true, none, none, none, none, none, false));
    }
}
