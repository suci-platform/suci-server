// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import com.ash.suci.dock.extract.DocumentText.Read;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The text layer of a PDF (Sprint 11, §1a), read by Apache PDFBox in a Java process of its own ({@link PdfReader}). A PDF is hostile
 * input: a few kilobytes can ask for gigabytes, and nothing inside a JVM can take back a thread or the heap that one parse uses. The process has
 * its own small heap and is killed when its time is up, so the worst a file can do is be skipped. The document goes to it and the text comes
 * back through pipes: neither is ever in a file, so an encrypted Edition stays encrypted on disk.
 *
 * <p>The same PDF gives the same text with the same PDFBox and Java, on any machine: settings are fixed and no installed font is read.
 * Thread-safe.
 */
public final class PdfText {

    /** How this reader uses PDFBox: a change to {@link PdfReader} that may change a text is a new one. */
    static final String VERSION = "1";
    static final String PDFBOX = "3.0.8";
    /** Named in the provenance and the facts of an Edition that came as a PDF. */
    public static final String EXTRACTOR = Tier1.EXTRACTOR + "+pdf/" + VERSION + "+pdfbox/" + PDFBOX;

    static final String NO_TEXT = "no text layer", ENCRYPTED = "encrypted", MALFORMED = "the PDF cannot be parsed", TOO_DEEP = "the PDF is nested too deeply";

    /**
     * The caps. {@code atOnce}: how many PDFs this node reads at the same time, each in a process of {@code heapMb} and about as much again
     * of a JVM's own; {@code javaOptions}: more options for that JVM (tests).
     */
    public record Settings(int maxPages, int maxChars, int heapMb, int seconds, int atOnce, List<String> javaOptions) {

        public static final Settings DEFAULT = new Settings(2_000, 10_000_000, 256, 30, 2, List.of());

        public Settings {
            range("max-pages", maxPages, 1, 100_000);
            range("max-chars", maxChars, 1, 100_000_000);
            range("heap-mb", heapMb, 32, 4_096);
            range("seconds", seconds, 1, 60);                         // a Dock step's claim is 120 s, and it may first wait as long for its turn
            range("at-once", atOnce, 1, 64);
            javaOptions = List.copyOf(javaOptions);
        }

        private static void range(String name, int value, int min, int max) {
            if (value < min || value > max) {
                throw new IllegalArgumentException("suci.dock.pdf." + name + " must be between " + min + " and " + max + ": " + value);
            }
        }
    }

    /** Every reader of this node is taken: the caller tries again later. */
    public static final class Busy extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Busy() {
            super("This node is reading as many PDFs as it may; try again.");
        }
    }

    private static final int WAIT_SECONDS = 50;

    private final Settings settings;
    private final Semaphore turns;
    private List<Path> classPath = List.of();

    public PdfText(Settings settings) {
        this.settings = settings;
        this.turns = new Semaphore(settings.atOnce(), true);
    }

    Read read(byte[] pdf) {
        try {
            if (!turns.tryAcquire(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new Busy();
            }
        } catch (InterruptedException e) {
            throw interrupted(e);
        }
        try {
            return run(pdf);
        } catch (IOException e) {
            throw new UncheckedIOException("The PDF reader could not be started: " + e.getMessage(), e);
        } finally {
            turns.release();
        }
    }

    private Read run(byte[] pdf) throws IOException {
        Process p = start();
        try {
            Thread.ofVirtual().name("suci-pdf-in").start(() -> {
                try (DataOutputStream out = new DataOutputStream(p.getOutputStream())) {
                    out.writeInt(pdf.length);
                    out.write(pdf);
                } catch (IOException e) {
                    // the process ended first; what it said, or did not say, is the answer
                }
            });
            int most = (int) Math.min(Integer.MAX_VALUE - 16L, 4L * settings.maxChars() + 4L * settings.maxPages() + 1024);
            FutureTask<byte[]> answer = new FutureTask<>(() -> p.getInputStream().readNBytes(most));
            Thread.ofVirtual().name("suci-pdf-out").start(answer);
            byte[] said;
            try {
                said = answer.get(settings.seconds(), TimeUnit.SECONDS);
                p.waitFor(1, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                return Read.skipped("reading the PDF took more than " + settings.seconds() + " seconds");
            } catch (ExecutionException e) {
                throw new IOException("its answer could not be read", e.getCause());
            } catch (InterruptedException e) {
                throw interrupted(e);
            }
            return answer(said, p);
        } finally {
            p.destroyForcibly();
        }
    }

    private Read answer(byte[] said, Process p) throws IOException {
        if (said.length == 0) {
            throw new IOException("Java gave no answer" + (p.isAlive() ? "" : " (exit " + p.exitValue() + ")"));      // this node's fault, not the file's
        }
        if (p.isAlive() || p.exitValue() != 0 || said.length == 1) {   // it began, and was ended by its heap's limit or the system
            return Read.skipped(p.isAlive() || p.exitValue() != PdfReader.OUT_OF_MEMORY ? "the PDF reader stopped on this file"
                    : "reading the PDF needs more than " + settings.heapMb() + " MB of memory");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(said, 1, said.length - 1));
        if (in.readByte() == PdfReader.SKIPPED) {
            return Read.skipped(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        int blank = in.readInt();
        int pages = in.readInt();
        List<Integer> ends = new ArrayList<>(pages);
        for (int i = 0; i < pages; i++) {
            ends.add(in.readInt());
        }
        return new Read(new String(in.readAllBytes(), StandardCharsets.UTF_8), null, EXTRACTOR, List.copyOf(ends), blank);
    }

    private Process start() throws IOException {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath();
        List<String> c = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx" + settings.heapMb() + "m", "-XX:MaxDirectMemorySize=16m", "-XX:MaxMetaspaceSize=96m", "-XX:+ExitOnOutOfMemoryError",
                // quick to start; one thread's work
                "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-Xshare:auto",
                // no file of its own: the JVM writes its counters and crash reports to /tmp or the current folder unless told not to
                "-XX:-UsePerfData", "-XX:-CreateCoredumpOnCrash", "-XX:ErrorFile=" + NULL_DEVICE,
                "-Djava.io.tmpdir=" + tmp, "-Duser.home=" + tmp, "-Djava.awt.headless=true",
                // the same on every machine
                "-Dfile.encoding=UTF-8", "-Duser.language=en", "-Duser.country=", "-Duser.timezone=UTC"));
        c.addAll(settings.javaOptions());
        c.addAll(List.of("-cp", String.join(java.io.File.pathSeparator, classPath(tmp).stream().map(Path::toString).toList()), PdfReader.class.getName(),
                String.valueOf(settings.maxPages()), String.valueOf(settings.maxChars()), String.valueOf(settings.seconds())));
        ProcessBuilder b = new ProcessBuilder(c).directory(tmp.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        childEnvironment(b.environment(), WINDOWS);
        return b.start();
    }

    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");
    /** Where the reader's crash report goes: nowhere. */
    static final String NULL_DEVICE = WINDOWS ? "NUL" : "/dev/null";
    /** What a JVM needs from the environment on Windows to start (sockets, its temporary files); nothing else is passed. */
    static final List<String> WINDOWS_KEEP = List.of("SystemRoot", "WINDIR", "TEMP", "TMP");

    /**
     * The reader starts with an empty environment (the server's secrets may be in its own), except on Windows, where a JVM without
     * {@code SystemRoot} cannot open a socket or load its libraries: those few names are kept, matched without regard to case.
     */
    static void childEnvironment(Map<String, String> env, boolean windows) {
        Map<String, String> kept = new java.util.LinkedHashMap<>();
        if (windows) {
            for (Map.Entry<String, String> e : env.entrySet()) {
                if (WINDOWS_KEEP.stream().anyMatch(k -> k.equalsIgnoreCase(e.getKey()))) {
                    kept.put(e.getKey(), e.getValue());
                }
            }
        }
        env.clear();
        env.putAll(kept);
    }

    /** The five jars the reader needs. Inside the server's jar they are not files, so they are copied once to the temporary folder. */
    private synchronized List<Path> classPath(Path tmp) throws IOException {
        if (!classPath.isEmpty() && classPath.stream().allMatch(Files::exists)) {
            return classPath;
        }
        Set<URL> from = new LinkedHashSet<>();
        for (Class<?> c : List.of(PdfReader.class, org.apache.pdfbox.Loader.class, org.apache.pdfbox.io.IOUtils.class, org.apache.fontbox.FontBoxFont.class,
                org.apache.commons.logging.LogFactory.class)) {
            from.add(c.getProtectionDomain().getCodeSource().getLocation());
        }
        List<Path> out = new ArrayList<>();
        Path folder = null;
        try {
            for (URL u : from) {
                if (u.getProtocol().equals("file")) {
                    out.add(Path.of(u.toURI()));
                    continue;
                }
                if (folder == null) {
                    folder = Files.createTempDirectory(tmp, "suci-pdf-");      // only this user may write there
                    folder.toFile().deleteOnExit();
                }
                Path jar = folder.resolve(out.size() + ".jar");
                try (InputStream in = jar(u).openStream()) {
                    Files.copy(in, jar);
                }
                jar.toFile().deleteOnExit();
                out.add(jar);
            }
        } catch (URISyntaxException e) {
            throw new IOException("a library is at no usable place: " + from, e);
        }
        classPath = List.copyOf(out);
        return classPath;
    }

    /** {@code jar:nested:/suci-app.jar/!BOOT-INF/lib/x.jar!/} is the root inside the jar; the jar itself is one level up. */
    private static URL jar(URL root) throws IOException, URISyntaxException {
        String s = root.toString();
        return s.startsWith("jar:") && s.endsWith("!/") ? new URI(s.substring(4, s.length() - 2)).toURL() : root;
    }

    private static IllegalStateException interrupted(InterruptedException e) {
        Thread.currentThread().interrupt();
        return new IllegalStateException("interrupted while reading a PDF", e);
    }
}
