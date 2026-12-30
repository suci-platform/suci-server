// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.diff;

/**
 * Why an item differs ({@code edition_diff_items.cause}). EXTRACTOR: the passage's text (its chunk_sha256) is the same on both sides and only the
 * extractor's fingerprint moved, so the reading changed and the document did not. Such items are shown apart, start no ripple, and are never
 * passages.
 */
public enum Cause {
    CONTENT, EXTRACTOR
}
