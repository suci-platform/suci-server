// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
/**
 * Information walls, crossings and break-glass (S17 §1, §2; the s17-walls lane). A wall is part of the reader's scope ({@link
 * com.ash.suci.records.walls.WallScope}, the schema's walled_paths, then {@code CardScope.walledOff}), never a check at a door: a walled
 * node is a missing node. Break-glass is a timed READ grant the scope query reads; it does not cross a wall.
 */
package com.ash.suci.records.walls;
