// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** The machine's (or the container's) memory, read before the child is started. Bytes; -1 when unknown, which never refuses a start. */
interface Memory {

    long total();

    long available();

    /**
     * Linux: {@code MemAvailable} of {@code /proc/meminfo} (free memory alone undercounts what the page cache gives back), capped by a cgroup v2
     * or v1 limit; the JDK's figure for the total is already container-aware. Windows and others: the JDK's operating-system bean.
     */
    static Memory system() {
        return new Memory() {
            @Override
            public long total() {
                return ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os ? os.getTotalMemorySize() : -1;
            }

            @Override
            public long available() {
                long free = ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os ? os.getFreeMemorySize() : -1;
                long meminfo = meminfo(Path.of("/proc/meminfo"));
                long avail = meminfo >= 0 ? meminfo : free;
                long room = cgroupRoom();
                return room >= 0 && (avail < 0 || room < avail) ? room : avail;
            }
        };
    }

    static long meminfo(Path file) {
        try {
            for (String line : Files.readAllLines(file)) {
                if (line.startsWith("MemAvailable:")) {
                    String[] p = line.substring(13).strip().split("\\s+");
                    return Long.parseLong(p[0]) * 1024L;
                }
            }
        } catch (IOException | RuntimeException e) {
            // not Linux, or a kernel without the line
        }
        return -1;
    }

    /** What the container may still take: its limit less its usage; -1 without a limit. */
    private static long cgroupRoom() {
        for (List<String> pair : List.of(List.of("/sys/fs/cgroup/memory.max", "/sys/fs/cgroup/memory.current"),
                List.of("/sys/fs/cgroup/memory/memory.limit_in_bytes", "/sys/fs/cgroup/memory/memory.usage_in_bytes"))) {
            try {
                String max = Files.readString(Path.of(pair.get(0))).strip();
                if (max.equals("max")) {
                    return -1;
                }
                long limit = Long.parseLong(max), used = Long.parseLong(Files.readString(Path.of(pair.get(1))).strip());
                if (limit <= 0 || limit >= Long.MAX_VALUE / 2) {
                    return -1;                                  // cgroup v1 writes a huge number for "no limit"
                }
                return Math.max(0, limit - used);
            } catch (IOException | RuntimeException e) {
                // next layout
            }
        }
        return -1;
    }
}
