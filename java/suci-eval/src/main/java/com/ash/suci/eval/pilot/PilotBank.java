// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.pilot;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bank of Example: the documents (the Library Exam's packaged copy of {@code suci-testdata}, so the kit needs no checkout), the people of the
 * pilot and their roles. One place for the names, so seeding and the tour cannot drift.
 */
public final class PilotBank {

    public static final String LIBRARY = "o=Bank of Example";
    public static final String RISK = "ou=Risk," + LIBRARY, FINANCE = "ou=Finance," + LIBRARY, COMPLIANCE = "ou=Compliance," + LIBRARY,
            BOARD = "ou=Board," + LIBRARY;
    public static final String MARKET = "ou=Market Risk," + RISK, CREDIT = "ou=Credit Risk," + RISK;
    public static final String MRLP = "cn=Market Risk Limits Policy," + MARKET;
    public static final String CCP = "cn=Counterparty Credit Policy," + CREDIT;
    public static final String MONITORING_SHEET = "cn=VaR Monitoring Limit Sheet," + MARKET;
    public static final String ESCALATION_SHEET = "cn=Rates Escalation Limit Sheet," + MARKET;
    public static final String CREDIT_SHEET = "cn=Credit Desk Limit Sheet," + CREDIT;

    /** The DSAR subject of stop 10: the data steward named in the kit's three limit sheets, two in Market Risk and one in Credit Risk. */
    public static final String DSAR_SUBJECT = "Dana Quill";
    public static final String SHELF_MARKET = "Market Risk Limits", SHELF_CREDIT = "Counterparty Credit";
    /** The question Priya asks before the policy changes, so that her answer has a notice to receive. */
    public static final String VAR_QUESTION = "What is the Value-at-Risk limit for the Rates portfolio?";
    public static final String CREDIT_QUESTION = "What is the unsecured exposure limit for a non-bank financial counterparty group?";

    public static final String ADMIN = "suci-dev-admin", APPROVER = "suci-dev-approver";
    public static final String AGENT = "priya-agent";

    /** One person and the roles they are given; {@code scope} null for a platform role. */
    public record Person(String id, String name, List<Grant> grants) {
    }

    public record Grant(String role, String scope) {
    }

    private static Grant g(String role, String scope) {
        return new Grant(role, scope);
    }

    public static final List<Person> PEOPLE = List.of(
            new Person("priya", "Priya", List.of(g("reader", RISK), g("reader", FINANCE))),
            new Person("marc", "Marc", List.of(g("curator", MARKET))),
            new Person("aisha", "Aisha", List.of(g("curator", RISK), g("curator", FINANCE), g("curator", COMPLIANCE))),
            new Person("daniel", "Daniel", List.of(g("compliance-officer", null))),
            new Person("elena", "Elena", List.of(g("admin", LIBRARY))),
            // Nadia reads Market Risk, so her DSAR case of stop 10 has places she reads and one (Credit Risk) routed to its owner
            new Person("nadia", "Nadia", List.of(g("privacy-officer", null), g("reader", MARKET))),
            new Person("karl", "Karl", List.of(g("key-custodian", null))),
            new Person("vera", "Vera", List.of(g("model-validator", null))),
            new Person("victor", "Victor (second model validator)", List.of(g("model-validator", null))),
            new Person("omar", "Omar", List.of(g("auditor", null))),
            new Person("sam", "Sam (Credit Risk only)", List.of(g("reader", CREDIT))));

    /** One Edition: where it goes, who acquires it, when it took effect and its text. */
    public record Doc(String key, String volume, String uploader, LocalDate effective, String classification, String text) {

        /**
         * The instant it took effect: its own date, or {@code now} (the moment it is acquired) when that is later, since a future date would
         * hide it from every reader. Always named, because an Edition without one counts as in force at every earlier moment too.
         */
        public Instant effectiveAt(Instant now) {
            Instant at = effective.atStartOfDay(ZoneOffset.UTC).toInstant();
            return at.isAfter(now) ? now : at;
        }
    }

    private static final String ROOT = "/exams/corpus/bank-of-example/";

    private static final List<String> FILES = List.of("board/board-minutes-2027-02/@1.md", "compliance/control-register/@3.md",
            "compliance/obligations-register/@2.md", "credit-risk/counterparty-credit-policy/@6.md", "credit-risk/counterparty-credit-policy/@7.md",
            "erm/issues-and-exceptions/@2.md", "erm/risk-appetite-statement/@3.md", "erm/risk-register/@5.md",
            "market-risk/daily-var-monitoring/@2.md", "market-risk/fx-desk-limits/@1.md", "market-risk/market-risk-limits-policy/@4.md",
            "market-risk/market-risk-limits-policy/@5.md", "market-risk/rates-desk-escalation/@1.md", "model-risk/model-inventory/@4.md",
            "model-risk/model-risk-standard/@2.md", "treasury/treasury-limits-handbook/@3.md");

    /**
     * Not part of the test bank: three limit sheets that restate the Rates VaR limit in a table of the policy's own columns. The server links a
     * quoted number to its source only when both are read with the same concept, which a table gives and a sentence of prose does not; so these
     * carry the ripple. The third is owned by someone who cannot read the policy, so that there is something to withhold (the boundary rule).
     */
    private static String sheet(String volume, String title, String owner) {
        return """
                ---
                call_number: %s
                edition: 1
                type: Procedure
                title: %s
                owner: %s
                effective_from: 2026-07-01
                classification: INTERNAL
                note: "Fictional document of \\"Bank of Example\\", added by the pilot kit. Not a real bank or policy."
                ---
                # %s

                The limit this desk works to, restated from the Market Risk Limits Policy. Questions about this sheet go to its data
                steward, Dana Quill.

                | Limit type | Portfolio | Scope | Amount | Currency |
                |---|---|---|---|---|
                | VaR | Rates | PORTFOLIO | 12000000 | EUR |
                """.formatted(volume, title, owner, title);
    }

    private static final Pattern LINE = Pattern.compile("(?m)^(call_number|effective_from|classification): *(.*)$");

    /** Every Edition, oldest first, so Time Machine has a past. */
    public static List<Doc> documents() throws IOException {
        List<Doc> out = new ArrayList<>();
        for (String f : FILES) {
            try (InputStream in = PilotBank.class.getResourceAsStream(ROOT + f)) {
                if (in == null) {
                    throw new IOException("the pilot's documents are not packaged: " + f);
                }
                out.add(doc(f, new String(in.readAllBytes(), StandardCharsets.UTF_8)));
            }
        }
        out.add(doc("kit/var-monitoring-limit-sheet/@1.md", sheet(MONITORING_SHEET, "VaR Monitoring Limit Sheet", "Head of Market Risk")));
        out.add(doc("kit/rates-escalation-limit-sheet/@1.md", sheet(ESCALATION_SHEET, "Rates Escalation Limit Sheet", "Head of Rates Trading")));
        out.add(doc("kit/credit-desk-limit-sheet/@1.md", sheet(CREDIT_SHEET, "Credit Desk Limit Sheet", "Head of Counterparty Credit Risk")));
        out.sort(Comparator.comparing(Doc::effective).thenComparing(Doc::key));
        return out;
    }

    private static Doc doc(String key, String text) {
        Map<String, String> front = new java.util.HashMap<>();
        Matcher m = LINE.matcher(text);
        while (m.find()) {
            front.putIfAbsent(m.group(1), m.group(2).strip());
        }
        String volume = place(front.get("call_number"));
        String uploader = volume.endsWith(MARKET) ? "marc" : volume.endsWith(BOARD) ? ADMIN : "aisha";
        return new Doc(key, volume, uploader, LocalDate.parse(front.get("effective_from")), front.getOrDefault("classification", "INTERNAL"), text);
    }

    /**
     * The directory holds Volumes in Stacks only; the test bank puts the Board's and Compliance's documents straight under their Wing, so each
     * of those gets a Stack {@code ou=General} between.
     */
    static String place(String callNumber) {
        for (String wing : List.of(BOARD, COMPLIANCE)) {
            if (callNumber.endsWith("," + wing) && callNumber.startsWith("cn=")) {
                return callNumber.substring(0, callNumber.length() - wing.length()) + "ou=General," + wing;
            }
        }
        return callNumber;
    }

    private PilotBank() {
    }
}
