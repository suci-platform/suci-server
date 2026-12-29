// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The system's shared temporary folder is recognised on Linux and on Windows, so that Sūci warns and keeps its own. */
class SystemTempTest {

    static final Map<String, String> WINDOWS = Map.of("TEMP", "C:\\Users\\ana\\AppData\\Local\\Temp", "TMP", "C:\\Users\\ana\\AppData\\Local\\Temp",
            "LOCALAPPDATA", "C:\\Users\\ana\\AppData\\Local", "SystemRoot", "C:\\Windows");

    @Test
    void theSystemsFolderIsKnownOnEitherSystem() {
        for (String t : new String[] {"", "/tmp", "/tmp/", "/var/tmp"}) {
            assertTrue(SuciApplication.isSystemTemp(t, Map.of()), t);
        }
        for (String t : new String[] {"C:\\Users\\ana\\AppData\\Local\\Temp\\", "c:/users/ana/appdata/local/temp", "C:\\Windows\\Temp"}) {
            assertTrue(SuciApplication.isSystemTemp(t, WINDOWS), t);
        }
        assertTrue(SuciApplication.isSystemTemp("D:\\scratch", Map.of("TEMP", "D:\\scratch\\")), "whatever %TEMP% names");
    }

    @Test
    void sucisOwnFolderIsNot() {
        assertFalse(SuciApplication.isSystemTemp("/var/lib/suci/tmp", Map.of()));
        assertFalse(SuciApplication.isSystemTemp("C:\\ProgramData\\Suci\\tmp", WINDOWS));
        assertFalse(SuciApplication.isSystemTemp("C:\\Users\\ana\\AppData\\Local\\Temp\\suci", WINDOWS));
    }
}
