// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm.bundled;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * One run of {@code llama-server} as a child of the Sūci server: on {@code 127.0.0.1} at a free port, with a fresh 256-bit key in a file only the
 * server's user can read, a clean environment, and its output appended to {@code <suci.home>/logs/llm-bundled.log}. Its process id and command
 * are written to {@code <suci.home>/run/llm-bundled-<node>.pid}, so that a later start can end it if the JVM was killed, and a shutdown hook
 * ends it with the JVM. The key and pid files carry the node id, so two nodes that share a home never end or read each other's child. Not
 * thread-safe: {@link BundledProvider} holds its lock around every use.
 */
final class Child {

    /** {@code llm-bundled-<node>.<extension>}: the node id kept to letters, digits, dot, dash and underscore, so it is a file name everywhere. */
    static String fileName(String nodeId, String extension) {
        String node = nodeId == null || nodeId.isBlank() ? "node" : nodeId.strip().replaceAll("[^A-Za-z0-9._-]", "_");
        return "llm-bundled-" + node + "." + extension;
    }
    private static final long LOG_ROTATE_BYTES = 16L << 20;
    private static final int LOG_KEEP = 3;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Child.class);

    private final Process process;
    private final int port;
    private final Path keyFile, pidFile;
    private final Thread hook;

    private Child(Process process, int port, Path keyFile, Path pidFile, Thread hook) {
        this.process = process;
        this.port = port;
        this.keyFile = keyFile;
        this.pidFile = pidFile;
        this.hook = hook;
    }

    /**
     * Starts the child. {@code command} is the executable (or, in tests, a stand-in) followed by its arguments; {@code port} and {@code keyFile}
     * are filled in by {@code args}. {@code keyFile} and {@code pidFile} are in the run folder, which is the child's working folder.
     * {@code libraryDir}: where the runtime's shared libraries are, on Linux.
     */
    static Child start(List<String> launcher, java.util.function.BiFunction<Integer, Path, List<String>> args, Path keyFile, Path pidFile, Path logFile,
            Path libraryDir) throws IOException {
        Path runDir = keyFile.getParent();
        PinnedFolder.createPrivate(runDir);
        writeKey(keyFile);
        int port = freePort();
        List<String> command = new ArrayList<>(launcher);
        command.addAll(args.apply(port, keyFile));
        Files.createDirectories(logFile.getParent());
        rotate(logFile);
        // S13 review item 20: the child's log is the server user's alone (rw-------, an owner-only ACL on Windows), before a byte is written
        if (!Files.exists(logFile)) {
            Files.createFile(logFile);
        }
        PinnedFolder.permissions(logFile, "rw-------");
        ProcessBuilder pb = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()))
                .redirectInput(ProcessBuilder.Redirect.from(nullFile())).directory(runDir.toFile());
        cleanEnvironment(pb.environment(), libraryDir);
        Process p = pb.start();
        Thread hook = Thread.ofPlatform().unstarted(() -> end(p.toHandle()));
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (IllegalStateException shuttingDown) {
            // S18 review, non-blocking 4: the JVM is already shutting down, so no hook would end this child: end it now
            end(p.toHandle());
            throw new IOException("the server is shutting down, so the bundled model's child was ended at once", shuttingDown);
        }
        String cmd = p.info().command().orElse(launcher.getFirst());
        Files.writeString(pidFile, p.pid() + "\n" + cmd + "\n", StandardCharsets.UTF_8);
        return new Child(p, port, keyFile, pidFile, hook);
    }

    int port() {
        return port;
    }

    Path keyFile() {
        return keyFile;
    }

    long pid() {
        return process.pid();
    }

    boolean alive() {
        return process.isAlive();
    }

    /**
     * Whether the child is still running {@code settle} from now: false as soon as it ends. A child that answered its warm-up and ended right
     * after is not ready, however good that one answer was.
     */
    boolean stillRunningAfter(Duration settle) throws InterruptedException {
        return !process.waitFor(settle.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Waits for {@code GET /health} to answer 200 (llama-server answers 503 while it loads); false when time runs out or the child ends first. */
    boolean awaitHealthy(Duration within) throws InterruptedException {
        long until = System.nanoTime() + within.toNanos();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1).build();
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health")).timeout(Duration.ofSeconds(5)).GET().build();
        while (System.nanoTime() < until) {
            if (!process.isAlive()) {
                return false;
            }
            if (healthy(http, req)) {
                return true;
            }
            Thread.sleep(200);
        }
        return false;
    }

    /** One {@code GET /health}; the provider asks it when a call fails, to tell a dead child from a slow one. */
    boolean healthy() {
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).version(HttpClient.Version.HTTP_1_1).build();
        return process.isAlive() && healthy(http, HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/health")).timeout(Duration.ofSeconds(5))
                .GET().build());
    }

    private static boolean healthy(HttpClient http, HttpRequest req) {
        try {
            return http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Ends the child (politely, then by force after 10 s) and removes its key and pid files. */
    void stop() {
        end(process.toHandle());
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException shuttingDown) {
            // the hook is running or about to: it ends the same process
        }
        PinnedFolder.deleteQuietly(keyFile);
        PinnedFolder.deleteQuietly(pidFile);
    }

    private static void end(ProcessHandle h) {
        if (!h.isAlive()) {
            return;
        }
        h.destroy();
        try {
            h.onExit().get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            h.destroyForcibly();
            try {
                h.onExit().get(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // the operating system has been asked; nothing more can be done from here
            }
        }
    }

    /**
     * A child left by a JVM that was killed: ended only if its process is still running and its command is the one written in the pid file, so a
     * reused process id is never touched. The same on Linux and Windows, through {@link ProcessHandle}.
     *
     * @return the process id that was ended, if one was
     */
    static Optional<Long> endOrphan(Path pidFile) {
        if (!Files.isRegularFile(pidFile)) {
            return Optional.empty();
        }
        try {
            List<String> lines = Files.readAllLines(pidFile, StandardCharsets.UTF_8);
            long pid = Long.parseLong(lines.getFirst().strip());
            String cmd = lines.size() > 1 ? lines.get(1).strip() : "";
            Optional<ProcessHandle> h = ProcessHandle.of(pid);
            boolean ours = h.isPresent() && h.get().isAlive() && !cmd.isEmpty() && h.get().info().command().map(c -> sameCommand(c, cmd)).orElse(false);
            if (ours) {
                LOG.warn("Bundled language model: ending the llama-server (process {}) left by an earlier run of this node.", pid);
                end(h.get());
            }
            Files.deleteIfExists(pidFile);
            return ours ? Optional.of(pid) : Optional.empty();
        } catch (IOException | RuntimeException e) {
            PinnedFolder.deleteQuietly(pidFile);
            return Optional.empty();
        }
    }

    private static boolean sameCommand(String running, String written) {
        try {
            return running.equals(written) || Path.of(running).toRealPath().equals(Path.of(written).toRealPath());
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** A free port on 127.0.0.1; the child binds it a moment later, and a port taken in between fails the start, which is tried again. */
    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    private static void writeKey(Path keyFile) throws IOException {
        byte[] k = new byte[32];
        new SecureRandom().nextBytes(k);
        Files.deleteIfExists(keyFile);
        Files.createFile(keyFile);
        PinnedFolder.permissions(keyFile, "rw-------");
        Files.writeString(keyFile, HexFormat.of().formatHex(k) + "\n", StandardCharsets.US_ASCII, StandardOpenOption.TRUNCATE_EXISTING);
    }

    /** No LLAMA_ARG_* (which would change the child's flags), no proxies, nothing of the server's own secrets: only what a process needs to run. */
    static void cleanEnvironment(Map<String, String> env, Path libraryDir) {
        Map<String, String> keep = new java.util.HashMap<>();
        for (String k : List.of("SystemRoot", "SYSTEMROOT", "windir", "WINDIR")) {
            String v = env.get(k);
            if (v != null) {
                keep.put(k, v);
            }
        }
        env.clear();
        env.putAll(keep);
        if (libraryDir != null && !isWindows()) {
            env.put("LD_LIBRARY_PATH", libraryDir.toString());
        }
    }

    static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
    }

    private static java.io.File nullFile() {
        return new java.io.File(isWindows() ? "NUL" : "/dev/null");
    }

    /** Keeps the last few logs: llm-bundled.log.1 is the newest old one. */
    static void rotate(Path log) throws IOException {
        if (!Files.isRegularFile(log) || Files.size(log) < LOG_ROTATE_BYTES) {
            return;
        }
        for (int i = LOG_KEEP - 1; i >= 1; i--) {
            Path from = log.resolveSibling(log.getFileName() + "." + i);
            if (Files.exists(from)) {
                Files.move(from, log.resolveSibling(log.getFileName() + "." + (i + 1)), StandardCopyOption.REPLACE_EXISTING);
            }
        }
        Files.move(log, log.resolveSibling(log.getFileName() + ".1"), StandardCopyOption.REPLACE_EXISTING);
    }
}
