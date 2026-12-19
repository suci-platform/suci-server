// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.persistence.epoch;

import com.ash.suci.core.epoch.EpochClock;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

/**
 * {@link EpochClock} on PostgreSQL (Sprint 10, §3). {@link #read} is one statement on a pooled connection; it is the check every cache
 * makes, so nothing here waits for a notification to be correct.
 *
 * <p>The listener is one dedicated connection outside the pool: {@code LISTEN suci_epoch} (and {@code suci_visibility}, for
 * {@link VisibleNow}) first, then a read of every epoch, so no bump between the two is missed; then it waits for notifications. When the
 * connection fails it reports {@link #listening()} false at once, and callers bypass their caches until it is back. Every reconnect tells
 * the bump listeners "{@value #ALL}": caches drop everything, since notifications may have been lost meanwhile.
 */
public final class PgEpochClock implements EpochClock, AutoCloseable {

    /** What a bump listener is told when every epoch may have moved (a reconnect). */
    public static final String ALL = "*";

    /** Opens the listener's own connection (never one from the pool: a pooled connection would be shared and recycled). */
    @FunctionalInterface
    public interface Connector {
        Connection open() throws SQLException;
    }

    static final String READ = "SELECT cache_name, epoch, now() FROM cache_epochs";

    private static final System.Logger LOG = System.getLogger(PgEpochClock.class.getName());
    private static final long POLL_MS = 250;
    private static final long PING_MS = 2_000;

    private final DataSource pool;
    private final Connector connector;
    private final List<Consumer<String>> bumps = new CopyOnWriteArrayList<>();
    private final List<Runnable> visibility = new CopyOnWriteArrayList<>();
    private final AtomicLong generation = new AtomicLong();
    private volatile boolean listening;
    private volatile boolean running;
    private volatile boolean dropNotifications;
    private volatile Connection current;
    private Thread thread;

    public PgEpochClock(DataSource pool, Connector connector) {
        this.pool = pool;
        this.connector = connector;
    }

    /** Starts the listener thread; {@link #listening()} turns true once it has listened and read. */
    public synchronized PgEpochClock start() {
        if (thread == null) {
            running = true;
            thread = Thread.ofPlatform().daemon().name("suci-epoch-listener").start(this::run);
        }
        return this;
    }

    @Override
    public Reading read() {
        try (Connection c = pool.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(READ)) {
            return reading(rs);
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the cache epochs: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean listening() {
        return listening;
    }

    @Override
    public void onBump(Consumer<String> listener) {
        bumps.add(listener);
    }

    /** Called when {@code suci_visibility} says a document's visibility changed (a hint for {@link VisibleNow}). */
    public void onVisibility(Runnable listener) {
        visibility.add(listener);
    }

    /** How many times the listener has connected and read: a cache drops entries made under an earlier generation's notifications. */
    public long generation() {
        return generation.get();
    }

    /** Tests only: notifications are received and thrown away, as if the network lost them (the readings must still keep caches right). */
    public void dropNotifications(boolean drop) {
        this.dropNotifications = drop;
    }

    /** Waits up to {@code millis} for the listener to be up; true when it is. */
    public boolean awaitListening(long millis) throws InterruptedException {
        long until = System.currentTimeMillis() + millis;
        while (!listening && System.currentTimeMillis() < until) {
            Thread.sleep(20);
        }
        return listening;
    }

    @Override
    public void close() {
        Thread t;
        synchronized (this) {
            running = false;
            t = thread;
            thread = null;
        }
        listening = false;
        Connection c = current;
        if (c != null) {
            try {
                c.close();
            } catch (SQLException ignored) {
                // closing a connection that is already gone
            }
        }
        if (t != null) {
            t.interrupt();                    // it may be sleeping before a reconnect to a database that is gone
            try {
                t.join(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void run() {
        long backoff = 100;
        while (running) {
            try (Connection c = connector.open()) {
                current = c;
                c.setAutoCommit(true);
                try (Statement st = c.createStatement()) {
                    st.execute("LISTEN suci_epoch");
                    st.execute("LISTEN suci_visibility");
                    try (ResultSet rs = st.executeQuery(READ)) {
                        reading(rs);                  // the database answers: the epochs are readable on this connection after LISTEN
                    }
                }
                generation.incrementAndGet();
                fire(ALL);
                visibility.forEach(Runnable::run);
                listening = true;
                backoff = 100;
                listen(c);
            } catch (SQLException | RuntimeException e) {
                if (running && (listening || backoff == 100)) {       // once per outage, not once per retry
                    LOG.log(System.Logger.Level.WARNING, "epoch listener lost its connection; caches are bypassed until it is back: " + e.getMessage());
                }
            } finally {
                listening = false;
                current = null;
            }
            if (running) {
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException e) {
                    return;
                }
                backoff = Math.min(backoff * 2, 5_000);
            }
        }
    }

    private void listen(Connection c) throws SQLException {
        PGConnection pg = c.unwrap(PGConnection.class);
        long pinged = System.currentTimeMillis();
        while (running) {
            PGNotification[] ns = pg.getNotifications((int) POLL_MS);
            if (ns != null && !dropNotifications) {
                boolean seen = false;
                for (PGNotification n : ns) {
                    if ("suci_epoch".equals(n.getName())) {
                        String p = n.getParameter();
                        int colon = p.lastIndexOf(':');
                        fire(colon < 0 ? ALL : p.substring(0, colon));
                    } else if ("suci_visibility".equals(n.getName())) {
                        seen = true;
                    }
                }
                if (seen) {
                    visibility.forEach(Runnable::run);
                }
            }
            if (System.currentTimeMillis() - pinged >= PING_MS) {
                // a half-open socket never fails a wait for notifications: a statement does
                try (Statement st = c.createStatement()) {
                    st.execute("SELECT 1");
                }
                pinged = System.currentTimeMillis();
            }
        }
    }

    private void fire(String name) {
        for (Consumer<String> b : bumps) {
            try {
                b.accept(name);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "a cache failed to drop entries for " + name + ": " + e.getMessage());
            }
        }
    }

    static Reading reading(ResultSet rs) throws SQLException {
        Map<String, Long> epochs = new TreeMap<>();
        OffsetDateTime now = null;
        while (rs.next()) {
            epochs.put(rs.getString(1), rs.getLong(2));
            now = rs.getObject(3, OffsetDateTime.class);
        }
        if (now == null) {
            throw new SQLException("cache_epochs is empty");
        }
        return new Reading(epochs, now.toInstant());
    }
}
