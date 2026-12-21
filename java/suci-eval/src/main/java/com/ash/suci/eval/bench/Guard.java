// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The disk guard: a thread that watches the free space of the scratch folder's disk (the benchmark's database is on the same one) and, below
 * the floor, runs the cleanup and halts the JVM with status 28 (as {@code heavy.sh} does), because a database that fills the disk takes every
 * other program on the machine with it.
 */
public final class Guard implements AutoCloseable {

    private final Path watched;
    private final long floorBytes;
    private final Runnable cleanup;
    private volatile boolean running = true;
    private final Thread thread;

    public Guard(Path watched, int minFreeGb, Runnable cleanup) {
        this.watched = watched;
        this.floorBytes = minFreeGb * 1024L * 1024L * 1024L;
        this.cleanup = cleanup;
        this.thread = Thread.ofPlatform().daemon().name("bench-disk-guard").start(this::run);
    }

    public static long freeBytes(Path p) {
        try {
            return Files.getFileStore(p).getUsableSpace();
        } catch (IOException e) {
            return Long.MAX_VALUE;
        }
    }

    private void run() {
        while (running) {
            if (freeBytes(watched) < floorBytes) {
                System.err.println("bench: free disk fell under " + floorBytes / (1024 * 1024 * 1024) + " GB: cleaning up and stopping");
                try {
                    cleanup.run();
                } finally {
                    Runtime.getRuntime().halt(28);
                }
            }
            try {
                Thread.sleep(3_000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    @Override
    public void close() {
        running = false;
        thread.interrupt();
    }
}
