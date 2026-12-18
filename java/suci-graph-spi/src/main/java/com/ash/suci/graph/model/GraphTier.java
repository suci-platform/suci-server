// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.model;

/** The three kinds of named graph (product document §8.6). */
public enum GraphTier {
    /** {@code urn:dn:...}: one per Edition; written once, never changed (shredding removes it whole). */
    EDITION,
    /** {@code urn:kg:...}: a domain knowledge graph; receives validated slices from many Editions; changes are recorded with transaction time. */
    DOMAIN,
    /** {@code urn:focus:...}: a Shelf's materialised subgraph; derived, rebuildable. */
    SHELF
}
