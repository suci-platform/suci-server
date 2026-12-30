// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The R2 claim rule (S12 contract, "R2 gate without benches", 2g): LIMITS, SIZING and the Release 2 section of the CHANGELOG each carry the five
 * "deferred" lines, and none of the three states a search time, rate or recall figure as measured in R2. A sentence claims when it dates a search
 * figure to R2 ("R2", "Release 2", "at 10k") or says one is shown or measured there, without saying it is not (not measured, deferred, target ...).
 * A sentence that puts the 200 ms p95 at a size past 10k or at any size, with no word that limits it, claims too.
 *
 * <p>A grep, on purpose: it is read by people who write the documents, and every sentence it flags is quoted in the gate report with its file and line.
 */
public final class DocsClaims {

    /** A sentence that claims more than the rule allows. */
    public record Claim(String file, int line, String sentence) {
    }

    /** What the check found: the sentences that claim too much, and the deferred lines a document lacks ("file: line"). */
    public record Result(List<Claim> claims, List<String> missingLines, List<String> missingFiles) {
        public boolean ok() {
            return claims.isEmpty() && missingLines.isEmpty() && missingFiles.isEmpty();
        }
    }

    public static final List<String> FILES = List.of("docs/LIMITS.md", "docs/SIZING.md", "CHANGELOG.md");

    /** The five lines the gate requires, as the ruling words them. */
    public static final List<String> DEFERRED = List.of(
            "Search time (fused p95) is not measured in Release 2: deferred to the performance run after R3. The 200 ms target is a target.",
            "Late lanes and query-embedding time: deferred to the performance run after R3.",
            "As-of search under 3 s and its document cap: deferred. The cap stays at its default of 2,000 documents and is not a measured figure; a search "
                    + "that runs out of time is refused.",
            "Recall of the index route is shown on the exam corpus only (recall@10 \u2265 0.9 at `ef_search` 200); at 10k, 1M and 10M passages it is deferred, "
                    + "and `ef_search` stays at its default.",
            "The timing judgement of the search routes on two copied worlds at 10k passages: deferred to the quiet leakage run before the pilot (S18).");

    private static final Pattern FIGURE = Pattern.compile("200\\s?ms");
    private static final Pattern BEYOND = Pattern.compile("(at|for|to|up to|on|with|reaches|reaching)\\s+(about\\s+)?([1-9]\\d*(\\.\\d+)?(\\s?m\\b| million)|"
            + "(1[1-9]|[2-9]\\d|[1-9]\\d{2,})\\s?k\\b|10\\.\\d*[1-9]\\d*\\s?k\\b|[1-9]\\d{0,2}(,\\d{3}){2,}|(1[1-9]|[2-9]\\d|[1-9]\\d{2}),\\d{3}|10,(?!000)\\d{3}"
            + "|(1[1-9]|[2-9]\\d)\\d{3}\\b|10(?!000)\\d{3}\\b|[1-9]\\d{5,})"
            + "|at any (size|scale)|at every (size|scale)|at scale|whatever the size",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LIMITED = Pattern.compile("\\bnot\\b|n't\\b|\\bno\\b|\\bonly\\b|\\bmiss|\\bmissed\\b|\\bfails?\\b|\\bupper bound\\b|"
            + "\\bstated limit|\\blimits?\\b|\\bnamed in limits\\b|\\bnot gated\\b|\\bcold\\b|\\br3\\b|\\bwithout\\b|\\bnever\\b|\\bunder the gate\\b|"
            + "\\bbefore\\b|\\bhistory\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern IN_R2 = Pattern.compile("\\bR2\\b(?! routes| run)|\\bRelease 2\\b|\\b(at|on) (10k\\b|10,000 passages)", Pattern.CASE_INSENSITIVE);
    private static final Pattern VALUE = Pattern.compile("\\d\\s?(ms|\u00b5s|s|seconds?|minutes?)\\b|\\d\\s?k?\\s?(/\\s?s\\b|quads? a second|searches a second|per second)|"
            + "recall[^.;]*?\\b([01]\\.\\d+|\\d+\\s?%)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SEARCH = Pattern.compile("search|p50|p95|p99|recall|late lane|\\bas[- ]of\\b|quer", Pattern.CASE_INSENSITIVE);
    private static final Pattern SAYS_NOT = Pattern.compile("not measured|not shown|not met|not run|not established|deferred|unproven|\\btarget\\b|\\bmiss(ed|es)?\\b|"
            + "not an R2 measurement|not a measurement", Pattern.CASE_INSENSITIVE);
    private static final Pattern SHOWN_IN_R2 = Pattern.compile("(?<!not )\\b(shown|measured)\\s+(at 10k|at 10,000 passages|in R2|in Release 2)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RELEASE_2 = Pattern.compile("^(#{1,3}) .*Release 2\\b.*");

    private DocsClaims() {
    }

    /** Checks the three documents under {@code root} (the repository). */
    public static Result check(Path root) throws IOException {
        List<Claim> claims = new ArrayList<>();
        List<String> missing = new ArrayList<>(), lacking = new ArrayList<>();
        for (String name : FILES) {
            Path f = root.resolve(name);
            if (!Files.isRegularFile(f)) {
                missing.add(name);
                continue;
            }
            List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                for (String sentence : sentences(lines.get(i))) {
                    if (claims(sentence)) {
                        claims.add(new Claim(name, i + 1, sentence.strip()));
                    }
                }
            }
            String carries = plain(String.join(" ", name.equals("CHANGELOG.md") ? release2(lines) : lines));
            for (String need : DEFERRED) {
                if (!carries.contains(plain(need))) {
                    lacking.add(name + ": " + need);
                }
            }
        }
        return new Result(List.copyOf(claims), List.copyOf(lacking), List.copyOf(missing));
    }

    /** The lines of the Release 2 section: from its heading to the next heading at its level or above. */
    private static List<String> release2(List<String> lines) {
        List<String> out = new ArrayList<>();
        int level = 0;
        for (String line : lines) {
            var m = RELEASE_2.matcher(line);
            if (level == 0 && m.matches()) {
                level = m.group(1).length();
            } else if (level > 0 && line.matches("#{1," + level + "} .*")) {
                break;
            } else if (level > 0) {
                out.add(line);
            }
        }
        return out;
    }

    private static String plain(String s) {
        return s.replace("*", "").replace("`", "").replaceAll("\\s+", " ");
    }

    /** Whether one sentence claims past the evidence. */
    static boolean claims(String sentence) {
        String s = plain(sentence);
        if (FIGURE.matcher(s).find() && BEYOND.matcher(s).find() && !LIMITED.matcher(s.toLowerCase(Locale.ROOT)).find()) {
            return true;
        }
        if (SEARCH.matcher(s).find() && SHOWN_IN_R2.matcher(s).find()) {
            return true;
        }
        return IN_R2.matcher(s).find() && VALUE.matcher(s).find() && SEARCH.matcher(s).find() && !SAYS_NOT.matcher(s).find();
    }

    /** A line's sentences: split after '.', ';' or ':' followed by a space, so a list of statements is judged one by one. */
    static List<String> sentences(String line) {
        List<String> out = new ArrayList<>();
        for (String s : line.split("(?<=[.;:])\\s+(?=[A-Z*(\"])")) {
            if (!s.isBlank()) {
                out.add(s);
            }
        }
        return out;
    }
}
