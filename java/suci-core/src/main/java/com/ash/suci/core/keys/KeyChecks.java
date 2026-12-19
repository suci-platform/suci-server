// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.keys;

import java.util.Optional;

/**
 * Where the fingerprints of LOCAL master keys are kept (the catalogue's key rings), so that every node of a cluster proves it holds the
 * key a ring was made with: a node with another key, or none, must not wrap or open anything with it.
 */
public interface KeyChecks {

    /** The fingerprint recorded for a LOCAL master key reference, if any. */
    Optional<String> expected(String ref);

    /** Records it where none is yet; returns the fingerprint now recorded (this one, or one another node recorded first). */
    String record(String ref, String checkValue);

    /** Nothing recorded, nothing refused: tests and single-node tools. */
    KeyChecks NONE = new KeyChecks() {
        @Override
        public Optional<String> expected(String ref) {
            return Optional.empty();
        }

        @Override
        public String record(String ref, String checkValue) {
            return checkValue;
        }
    };
}
