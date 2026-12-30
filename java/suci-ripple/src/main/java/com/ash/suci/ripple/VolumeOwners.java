// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ripple;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/**
 * Who owns a document now ({@code volume_owners}, owner decision 2): the named person or group, else {@link Owner.Curators}. Setting an owner
 * ({@code volume.owner.set}) is done at once by a curator at the Volume and audited, with no maker-checker.
 */
public interface VolumeOwners {

    /** The owner of the Volume as recorded now: never null. */
    Owner now(Connection c, UUID volume) throws SQLException;
}
