// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.identity;

import java.time.Instant;

/** A sign-in session kept by the server: any console instance serves any user; signing out on one ends it everywhere. */
public record AuthSession(String id, String username, Instant createdAt, Instant expiresAt) {
}
