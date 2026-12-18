// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.access;

/** ALLOW or DENY. DENY always wins over ALLOW, wherever each is granted on the path. */
public enum Effect { ALLOW, DENY }
