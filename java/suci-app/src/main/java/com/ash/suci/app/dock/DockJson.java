// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.dock;

import com.fasterxml.jackson.databind.JsonNode;

/** JSON text from the Dock's storage, as a tree for the API. */
public final class DockJson {
    private DockJson() {
    }

    public static JsonNode parse(String json) {
        return DockService.parse(json);
    }
}
