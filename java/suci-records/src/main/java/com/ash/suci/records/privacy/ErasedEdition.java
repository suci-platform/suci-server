// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.privacy;

import com.ash.suci.core.CallNumber;
import java.util.UUID;

/**
 * One Edition of an erasure request (erasure_request_cards): PENDING, DESTROYED (by whom, with which certificate) or FAILED (with a code such
 * as {@code held}; never free text).
 */
public record ErasedEdition(UUID cardId, CallNumber volume, int edition, String state, String destroyedBy, UUID certificateId, String failure) {
}
