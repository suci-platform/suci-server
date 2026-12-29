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
 * The R2 claim rule (S12 §6 item 2, as amended): the tag is blocked if LIMITS, SIZING or the release notes claim more than "200 ms p95 is shown
 * at 10k only". A sentence claims more when it names the 200 ms figure together with a size past 10k ("at 1M", "up to 30,000 passages", "at any size",
 * "at scale") and carries no word that limits it (not, only, missed, upper bound, stated limit ...). LIMITS must also say it in so many words: a
 * sentence with "200 ms p95" and "10k only" (or "only at 10k").
 *
 * <p>A grep, on purpose: it is read by people who write the documents, and every sentence it flags is quoted in the gate report with its file and line.
 */
public final class DocsClaims {

    /** A sentence that claims more than the rule allows. */
    public record Claim(String file, int line, String sentence) {
    }

    /** What the check found: the sentences that claim too much, and whether LIMITS states the rule. */
    public record Result(List<Claim> claims, boolean limitsStatesIt, List<String> missingFiles) {
        public boolean ok() {
            return claims.isEmpty() && limitsStatesIt && missingFiles.isEmpty();
        }
    }

    public static final List<String> FILES = List.of("docs/LIMITS.md", "docs/SIZING.md", "CHANGELOG.md");

    private static final Pattern FIGURE = Pattern.compile("200\\s?ms");
    private static final Pattern BEYOND = Pattern.compile("(at|for|to|up to|on|with|reaches|reaching)\\s+(about\\s+)?([1-9]\\d*(\\.\\d+)?(\\s?m\\b| million)|"
            + "(1[1-9]|[2-9]\\d|[1-9]\\d{2,})\\s?k\\b|[1-9]\\d{0,2}(,\\d{3}){2,}|(1[1-9]|[2-9]\\d|[1-9]\\d{2}),\\d{3}|(1[1-9]|[2-9]\\d)\\d{3}\\b|[1-9]\\d{5,})"
            + "|at any (size|scale)|at every (size|scale)|at scale|whatever the size",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LIMITED = Pattern.compile("\\bnot\\b|n't\\b|\\bno\\b|\\bonly\\b|\\bmiss|\\bmissed\\b|\\bfails?\\b|\\bupper bound\\b|"
            + "\\bstated limit|\\blimits?\\b|\\bnamed in limits\\b|\\bnot gated\\b|\\bcold\\b|\\br3\\b|\\bwithout\\b|\\bnever\\b|\\bunder the gate\\b|"
            + "\\bbefore\\b|\\bhistory\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern STATES_IT = Pattern.compile("200\\s?ms p95.*(10k only|only at 10k)|(10k only|only at 10k).*200\\s?ms p95", Pattern.CASE_INSENSITIVE);

    private DocsClaims() {
    }

    /** Checks the three documents under {@code root} (the repository). */
    public static Result check(Path root) throws IOException {
        List<Claim> claims = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        boolean states = false;
        for (String name : FILES) {
            Path f = root.resolve(name);
            if (!Files.isRegularFile(f)) {
                missing.add(name);
                continue;
            }
            List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                for (String sentence : sentences(lines.get(i))) {
                    if (name.equals("docs/LIMITS.md") && STATES_IT.matcher(sentence).find()) {
                        states = true;
                    }
                    if (claims(sentence)) {
                        claims.add(new Claim(name, i + 1, sentence.strip()));
                    }
                }
            }
        }
        return new Result(List.copyOf(claims), states, List.copyOf(missing));
    }

    /** Whether one sentence claims 200 ms p95 past 10k without limiting it. */
    static boolean claims(String sentence) {
        String s = sentence.replace("*", "").replace("`", "");
        return FIGURE.matcher(s).find() && BEYOND.matcher(s).find() && !LIMITED.matcher(s.toLowerCase(Locale.ROOT)).find();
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
