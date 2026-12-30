// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.records.holds;

import com.ash.suci.core.CallNumber;
import java.util.UUID;

/** What a matter holds (matter_scopes.kind). */
public sealed interface MatterScope {
    /** Everything under a node, Editions published later included. */
    record Node(CallNumber node) implements MatterScope {
    }

    /** Every Edition of one Volume. */
    record Volume(CallNumber volume) implements MatterScope {
    }

    /** One Edition. */
    record Card(UUID cardId) implements MatterScope {
    }

    /** The Editions a person acquired and those of the Volumes they own (cut line 5). */
    record Custodian(String principalId) implements MatterScope {
    }
}
