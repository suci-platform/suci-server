// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.search;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Who else used the machine while the bench measured (S12 contract §4a item 3: the load is noted per cell, and a run that shared the machine
 * with another build is repeated). A sampler thread reads {@code /proc} once a second and adds up the CPU time of every process that is not
 * the bench's own (this JVM and its ancestors: surefire's parent, Maven, heavy.sh) and not a {@code postgres} process (the bench's database,
 * whose work is the bench's), by command name. A cell takes a {@link Mark} at its start and asks {@link #since} at its end: the average number
 * of cores the others took, the load average at both ends and the busiest others. More than {@code maxForeignCores} on average marks the cell
 * shared. Linux only; elsewhere nothing is known and no cell is marked.
 *
 * <p>Threads: the sampler alone writes its totals; readers see them through a {@link ConcurrentHashMap} and a volatile, never a lock.
 */
final class SearchBenchMachine implements AutoCloseable {

    /** Clock ticks a second on Linux ({@code getconf CLK_TCK}); every distribution the bench runs on uses 100. */
    static final double TICKS = 100;

    /** Cumulative ticks by command, of processes that are not the bench's. */
    private final Map<String, Long> foreign = new ConcurrentHashMap<>();
    /** The last ticks seen per pid, so a process is counted from when it was first seen (the sampler's own state). */
    private final Map<Long, Long> lastByPid = new HashMap<>();
    private final Set<Long> ours = new HashSet<>();
    private volatile long postgresTicks;
    private volatile boolean running = true;
    private final Thread sampler;
    private final boolean linux = Files.isDirectory(Path.of("/proc/self"));

    /** A cell's start: the totals then. */
    record Mark(long nanos, Map<String, Long> foreign, long postgres, double load) {
    }

    SearchBenchMachine() {
        ProcessHandle me = ProcessHandle.current();
        for (ProcessHandle p = me; p != null; p = p.parent().orElse(null)) {
            ours.add(p.pid());
        }
        sampler = Thread.ofPlatform().daemon().name("search-bench-machine").start(() -> {
            while (running) {
                sample();
                try {
                    Thread.sleep(1_000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
    }

    private void sample() {
        if (!linux) {
            return;
        }
        Map<Long, Long> seen = new HashMap<>();
        long pg = 0;
        try (Stream<Path> all = Files.list(Path.of("/proc"))) {
            for (Path p : all.toList()) {
                String name = p.getFileName().toString();
                if (!name.chars().allMatch(Character::isDigit)) {
                    continue;
                }
                long pid = Long.parseLong(name);
                Stat st;
                try {
                    st = parse(Files.readString(p.resolve("stat")));
                } catch (Exception e) {
                    continue;                                          // gone since it was listed
                }
                if (st == null || ours.contains(pid)) {
                    continue;
                }
                long before = lastByPid.getOrDefault(pid, -1L);
                seen.put(pid, st.ticks());
                long delta = before < 0 ? 0 : Math.max(0, st.ticks() - before);   // first sight counts nothing: what it did before is not ours to judge
                if (st.comm().startsWith("postgres")) {
                    pg += delta;
                } else if (delta > 0) {
                    foreign.merge(st.comm(), delta, Long::sum);
                }
            }
        } catch (Exception e) {
            return;
        }
        lastByPid.clear();
        lastByPid.putAll(seen);
        postgresTicks += pg;                                           // one writer: the sampler
    }

    /** A process's command and its user plus system ticks, from a {@code /proc/<pid>/stat} line; null when it cannot be read. */
    record Stat(String comm, long ticks) {
    }

    /** The command is between the first '(' and the last ')', and may hold spaces and parentheses; utime and stime are fields 14 and 15. */
    static Stat parse(String line) {
        int open = line.indexOf('('), close = line.lastIndexOf(')');
        if (open < 0 || close < open) {
            return null;
        }
        String[] rest = line.substring(close + 2).trim().split("\\s+");
        if (rest.length < 13) {
            return null;
        }
        return new Stat(line.substring(open + 1, close), Long.parseLong(rest[11]) + Long.parseLong(rest[12]));
    }

    Mark mark() {
        return new Mark(System.nanoTime(), Map.copyOf(foreign), postgresTicks, SearchBenchRun.load());
    }

    /** What the others took since the mark: their average cores, postgres's, the load average then and now, the busiest five. */
    Map<String, Object> since(Mark m, double maxForeignCores) {
        double seconds = Math.max(1e-3, (System.nanoTime() - m.nanos()) / 1e9);
        Map<String, Long> delta = new HashMap<>();
        foreign.forEach((k, v) -> {
            long d = v - m.foreign().getOrDefault(k, 0L);
            if (d > 0) {
                delta.put(k, d);
            }
        });
        double cores = delta.values().stream().mapToLong(Long::longValue).sum() / TICKS / seconds;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("seconds", Math.round(seconds));
        out.put("loadAverage1mAtStart", m.load());
        out.put("loadAverage1mAtEnd", SearchBenchRun.load());
        out.put("otherProcessesCores", SearchBenchRun.round(cores));
        out.put("postgresCores", SearchBenchRun.round((postgresTicks - m.postgres()) / TICKS / seconds));
        Map<String, Double> top = new LinkedHashMap<>();
        delta.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(5)
                .forEach(e -> top.put(e.getKey(), SearchBenchRun.round(e.getValue() / TICKS / seconds)));
        out.put("busiestOthersCores", top);
        out.put("shared", linux && shared(cores, maxForeignCores));
        if (!linux) {
            out.put("note", "no /proc: who else used the machine is not known");
        }
        return out;
    }

    /** Whether the machine can be watched at all ({@code /proc}). */
    boolean knows() {
        return linux;
    }

    /** Whether the others' average cores mark a cell as shared with another build. */
    static boolean shared(double otherCores, double maxForeignCores) {
        return otherCores > maxForeignCores;
    }

    /** The cells, by name, that stayed shared after their repeats. */
    static List<String> sharedOf(Map<String, Map<String, Object>> machineByCell) {
        return machineByCell.entrySet().stream().filter(e -> Boolean.TRUE.equals(e.getValue().get("shared"))).map(Map.Entry::getKey).sorted().toList();
    }

    @Override
    public void close() {
        running = false;
        sampler.interrupt();
    }
}
