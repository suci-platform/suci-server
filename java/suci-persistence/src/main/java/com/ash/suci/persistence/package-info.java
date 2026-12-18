// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * Sūci Persistence: all PostgreSQL code. The connection pool (schema {@code suci} only), the one schema file (ADR-019), the stores that
 * implement {@code suci-core}'s interfaces (the Directory first), the cluster tables and, from Sprint 8, the PostgreSQL graph provider.
 * No other module talks to the database.
 */
package com.ash.suci.persistence;
