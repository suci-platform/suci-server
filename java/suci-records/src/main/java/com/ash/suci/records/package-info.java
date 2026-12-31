// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * Sūci Records (Sprint 17): retention, legal hold, disposition and its certificates, DSAR and erasure, review workflows, information walls
 * and break-glass. The foundation lane gives the signatures and types only; the walls, records, privacy and workflow lanes implement them on
 * the schema's tables (db/suci-schema.sql, 0.29.0).
 *
 * <p>The rule for the whole module: a wall only takes away; a hold only keeps; and the two doors that add (break-glass and a crossing) are
 * ordinary grants with a reason, a second person, an end and a review. No part of it reads content by a path of its own. Whatever it says to
 * a caller who may not see a thing is the 404 of a missing thing; errors are one sentence; audit outcomes are ALLOWED, DENIED or FAILED.
 */
package com.ash.suci.records;
