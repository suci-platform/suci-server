// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.exam;

import com.ash.suci.app.dock.DockService;
import com.ash.suci.app.editions.EditionService;
import com.ash.suci.app.security.Authority;
import com.ash.suci.app.security.SubtreeScope;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.access.Permission;
import com.ash.suci.core.access.PrincipalKind;
import com.ash.suci.core.directory.NodeType;
import com.ash.suci.eval.exam.Corpus;
import com.ash.suci.llm.Hashes;
import com.ash.suci.persistence.PgAccessControl;
import com.ash.suci.persistence.PgDirectory;
import com.ash.suci.persistence.PgEditions;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/**
 * The exam Library ({@code suci.exam.library}): the corpus is acquired here, a Volume per document and its Editions in order, and the exam
 * reads it as its own SERVICE principal, which holds READ here and nowhere else. A second SERVICE principal, holding no READ here, asks every
 * question again: it must see nothing. Both are the server's own and are made on first use; anything else they hold stops the exam, so an
 * exam never reads bank data and never answers a question with it.
 */
@Component
public class ExamLibrary {

    private static final String GRANTOR = "suci-server";

    private final DataSource ds;
    private final ExamSettings settings;
    private final Authority authority;
    private final EditionService editions;
    private final DockService dock;

    public ExamLibrary(DataSource ds, ExamSettings settings, Authority authority, EditionService editions, DockService dock) {
        this.ds = ds;
        this.settings = settings;
        this.authority = authority;
        this.editions = editions;
        this.dock = dock;
    }

    public CallNumber root() {
        return settings.library();
    }

    /** The exam Library's node, if it exists yet. */
    public Optional<UUID> nodeId() {
        return new PgDirectory(ds).find(settings.library()).map(n -> n.id());
    }

    /**
     * Makes the exam Library's root node where missing and returns its id: called when a run is queued, for every exam kind, so the Library a
     * signed report is read through exists before the first report does (S18 review ruling 4).
     */
    public UUID ensureRoot() {
        PgDirectory dir = new PgDirectory(ds);
        node(dir, settings.library(), NodeType.LIBRARY);
        return dir.find(settings.library()).map(n -> n.id()).orElseThrow();
    }

    /** Whether {@code who} reads the whole exam Library now: READ over its root and no denial anywhere in it. */
    public boolean readsWhole(String who) {
        SubtreeScope s = authority.scopeNow(authority.read(), who, Permission.READ);
        CallNumber root = settings.library();
        return s.allowed().stream().anyMatch(a -> a.contains(root)) && s.denied().stream().noneMatch(d -> root.contains(d) || d.contains(root));
    }

    /** Makes the Library, its nodes and its two principals where missing, and acquires every corpus file it does not hold yet; waits for the Dock. */
    public void prepare(Corpus corpus) {
        CallNumber root = settings.library();
        PgDirectory dir = new PgDirectory(ds);
        node(dir, root, NodeType.LIBRARY);
        principals(root);
        List<UUID> acquired = new ArrayList<>();
        for (Map.Entry<String, List<String>> doc : Corpus.documents(corpus.files().keySet()).entrySet()) {
            Corpus.Place p = Corpus.place(doc.getValue().getFirst());
            CallNumber wing = CallNumber.parse("ou=" + p.wing() + "," + root), stack = CallNumber.parse("ou=" + p.stack() + "," + wing);
            CallNumber volume = CallNumber.parse(p.callNumber(root.toString()));
            node(dir, wing, NodeType.WING);
            node(dir, stack, NodeType.STACK);
            node(dir, volume, NodeType.VOLUME);
            PgEditions.Volume v = editions.volume(volume);
            List<String> held = editions.cards(v.nodeId()).stream().map(PgEditions.Card::sha256).toList();
            for (String file : doc.getValue()) {
                byte[] bytes = corpus.bytes(file);
                String sha = Hashes.sha256(bytes);
                if (held.contains(sha)) {
                    continue;
                }
                var a = dock.acquire(settings.principal(), v, new EditionService.Upload(bytes, "text/markdown", file.substring(file.lastIndexOf('/') + 1), null,
                        null, false, false, null, null), "exam:" + volume + ":" + sha);
                acquired.add(a.acquisition());
            }
        }
        if (!acquired.isEmpty()) {
            dock.wake();
            await(acquired);
        }
    }

    /** Checks that the exam's reader reads only the exam Library and that the blind reader reads none of it. */
    public void checkReaders() {
        CallNumber root = settings.library();
        SubtreeScope exam = authority.scopeNow(authority.read(), settings.principal(), Permission.READ);
        if (exam.allowed().isEmpty() || exam.allowed().stream().anyMatch(a -> !root.contains(a))) {
            throw new IllegalStateException("The exam's principal " + settings.principal() + " may read outside the exam Library, so the exam does not run.");
        }
        SubtreeScope blind = authority.scopeNow(authority.read(), settings.blind(), Permission.READ);
        if (blind.allowed().stream().anyMatch(a -> a.contains(root) || root.contains(a))) {
            throw new IllegalStateException("The blind reader " + settings.blind() + " may read part of the exam Library, so the exam does not run.");
        }
    }

    private void principals(CallNumber root) {
        PgAccessControl ac = new PgAccessControl(ds);
        for (String p : List.of(settings.principal(), settings.blind())) {
            if (!exists(p)) {
                try {
                    ac.addPrincipal(p, PrincipalKind.SERVICE, p.equals(settings.principal()) ? "Library Exam reader" : "Library Exam blind reader");
                } catch (RuntimeException raced) {
                    // another node made it first
                }
            }
        }
        if (!readsWhole(settings.principal())) {
            ac.assignRole(settings.principal(), "reader", root, Instant.now().minusSeconds(1), GRANTOR);
        }
    }

    private boolean exists(String principal) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT 1 FROM principals WHERE principal_id = ?")) {
            ps.setString(1, principal);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The exam's principals could not be read.", e);
        }
    }

    private static void node(PgDirectory dir, CallNumber cn, NodeType type) {
        if (dir.find(cn).isPresent()) {
            return;
        }
        try {
            dir.add(cn, type, cn.rdns().getFirst().value());
        } catch (RuntimeException raced) {
            if (dir.find(cn).isEmpty()) {
                throw raced;
            }
        }
    }

    private void await(List<UUID> acquisitions) {
        long until = System.nanoTime() + settings.prepare().toNanos();
        while (true) {
            int running, failed;
            try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT count(*) FILTER (WHERE state = 'RUNNING'), "
                    + "count(*) FILTER (WHERE state IN ('FAILED','HELD')) FROM acquisitions WHERE acquisition_id = ANY (?)")) {
                Array ids = c.createArrayOf("uuid", acquisitions.toArray());
                ps.setArray(1, ids);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    running = rs.getInt(1);
                    failed = rs.getInt(2);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("The exam Library's acquisitions could not be read.", e);
            }
            if (failed > 0) {
                throw new IllegalStateException(failed + " corpus files could not be acquired into the exam Library.");
            }
            if (running == 0) {
                return;
            }
            if (System.nanoTime() > until) {
                throw new IllegalStateException("The corpus was not acquired into the exam Library within " + settings.prepare().toMinutes() + " minutes.");
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("The exam was interrupted while the corpus was acquired.");
            }
        }
    }
}
