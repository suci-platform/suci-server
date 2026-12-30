// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.librarian;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Retention of the Librarian's sealed text (owner decision 5, review L10): every node forgets, one batch at a time, the question and answer
 * of answers older than {@code suci.librarian.retention-days}; only their hashes stay. The schema's {@code librarian_expire} takes its rows
 * with {@code FOR UPDATE SKIP LOCKED}, so nodes running at once never forget the same answer twice, and it refuses less than six months.
 * Logs a count of forgotten answers only, never what they said.
 */
@Component
public class LibrarianExpiry {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(LibrarianExpiry.class);

    private final Librarian librarian;

    public LibrarianExpiry(Librarian librarian) {
        this.librarian = librarian;
    }

    @Scheduled(initialDelayString = "${suci.librarian.expire-seconds:3600}000", fixedDelayString = "${suci.librarian.expire-seconds:3600}000")
    public void expire() {
        try {
            int n = librarian.expire();
            if (n > 0) {
                LOG.info("Librarian: forgot the sealed text of {} answers past retention", n);
            }
        } catch (RuntimeException e) {
            LOG.warn("Librarian: forgetting answers past retention failed and will run again: {}", e.getMessage());
        }
    }
}
