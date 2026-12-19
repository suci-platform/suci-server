// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

/**
 * NODE roles (reader, writer, curator, admin) are held at any node and cover its subtree; whoever holds role.assign there may grant them.
 * PLATFORM roles (system-admin, auditor, compliance-officer, key-custodian, examiner, agent) only a holder of role.manage may grant.
 */
public enum RoleLevel {
    NODE,
    PLATFORM
}
