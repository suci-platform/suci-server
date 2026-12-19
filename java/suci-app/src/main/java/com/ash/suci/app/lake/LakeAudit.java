// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.lake;

import com.ash.suci.dock.lake.LakeEditionException;
import com.ash.suci.dock.lake.LakeFiles;
import com.ash.suci.persistence.PgEditions;
import com.ash.suci.trust.sign.Canonical;
import com.ash.suci.trust.sign.SigningKey;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The lake audit (F-LAKE-03; SEC 17a-4's audit-trail alternative): checks, outside the database, that a Library's catalogue is the chain it
 * was (each card's hash recomputed from its fields and the hash before it, no number missing), that every lake file is still what was
 * written (size and SHA-256), and, in an object store with Object Lock, that each file is still locked until its card's date. A head
 * signed by this node is returned: kept elsewhere and given back later, it shows that nothing was cut from the end of the chain.
 */
public final class LakeAudit {

    public static final String HEAD_PURPOSE = "suci-chain-head/1";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ZERO = "0".repeat(64);
    private static final int PAGE = 1000;
    private static final int MAX_PROBLEMS = 200;

    private final PgEditions editions;
    private final LakeFiles files;
    private final SigningKey signer;
    private final String nodeId;
    private final Clock clock;

    public LakeAudit(PgEditions editions, LakeFiles files, SigningKey signer, String nodeId, Clock clock) {
        this.editions = editions;
        this.files = files;
        this.signer = signer;
        this.nodeId = nodeId;
        this.clock = clock;
    }

    /** A head kept from an earlier audit: the chain must still hold it. */
    public record Head(long seq, String hash) {
    }

    /**
     * Audits a Library. {@code checkFiles}: re-read every lake file (slow on a large Library); {@code earlier}: a head from an earlier
     * audit, or null.
     */
    public Map<String, Object> audit(UUID library, String libraryName, boolean checkFiles, Head earlier) {
        long t0 = System.nanoTime();
        List<Map<String, Object>> problems = new ArrayList<>();
        int[] counted = new int[3];                      // cards, files, locks checked
        String prev = ZERO;
        long seq = 0;
        String earlierFound = null;
        boolean lockStore = files instanceof LakeFiles.S3;
        for (List<PgEditions.Link> page = editions.chain(library, 0, PAGE); !page.isEmpty(); page = editions.chain(library, seq, PAGE)) {
            for (PgEditions.Link l : page) {
                counted[0]++;
                if (l.seq() != seq + 1) {
                    problem(problems, "GAP", null, "cards " + (seq + 1) + " to " + (l.seq() - 1) + " are missing from the chain");
                    prev = null;                          // the link after a gap cannot be checked against what is gone
                }
                if (prev != null && !link(prev, l).equals(l.hash())) {
                    problem(problems, "CHANGED", l, "card " + l.seq() + " does not match its chain hash: it was changed after it was recorded");
                }
                if (earlier != null && l.seq() == earlier.seq()) {
                    earlierFound = l.hash();
                }
                if (checkFiles) {
                    for (JsonNode f : read(l.lakeFilesJson())) {
                        String path = f.path("path").asText();
                        counted[1]++;
                        try {
                            var facts = files.facts(path);
                            if (facts.isEmpty()) {
                                problem(problems, "MISSING", l, path + " is gone from the lake");
                            } else if (facts.get().bytes() != f.path("bytes").asLong() || !facts.get().sha256().equals(f.path("sha256").asText())) {
                                problem(problems, "MODIFIED", l, path + " is not the file that was written");
                            }
                            if (lockStore && "OBJECT_LOCK".equals(l.lakeProtection())) {
                                counted[2]++;
                                Instant until = ((LakeFiles.S3) files).retainedUntil(path);
                                if (until == null || until.isBefore(l.retainUntil())) {
                                    problem(problems, "UNLOCKED", l, path + " is locked until " + until + ", not " + l.retainUntil());
                                }
                            }
                        } catch (LakeEditionException e) {
                            problem(problems, "UNREADABLE", l, path + ": " + e.getMessage());
                        }
                    }
                }
                prev = l.hash();
                seq = l.seq();
            }
        }
        if (earlier != null) {
            if (earlier.seq() > seq) {
                problem(problems, "TRUNCATED", null, "an earlier head held card " + earlier.seq() + "; the chain now ends at " + seq);
            } else if (earlierFound == null || !earlierFound.equals(earlier.hash())) {
                problem(problems, "FORKED", null, "card " + earlier.seq() + " is not the one the earlier head holds");
            }
        }
        Map<String, Object> head = new LinkedHashMap<>();
        head.put("library", libraryName);
        head.put("libraryId", library.toString());
        head.put("seq", seq);
        head.put("hash", seq == 0 ? ZERO : prev == null ? null : prev);
        head.put("at", clock.instant().toString());
        head.put("node", nodeId);
        head.put("signingKey", signer.keyId());
        String manifest = Canonical.json(head);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("library", libraryName);
        out.put("verdict", problems.isEmpty() ? "INTACT" : "TAMPERED");
        out.put("cards", counted[0]);
        out.put("filesChecked", checkFiles ? counted[1] : null);
        out.put("locksChecked", checkFiles && lockStore ? counted[2] : null);
        out.put("store", lockStore ? "OBJECT_STORE" : "FOLDER");
        out.put("problems", problems);
        out.put("head", head);
        out.put("signedHead", Map.of("manifest", manifest, "signature", Base64.getEncoder().encodeToString(signer.sign(HEAD_PURPOSE,
                manifest.getBytes(StandardCharsets.UTF_8))), "purpose", HEAD_PURPOSE));
        out.put("millis", (System.nanoTime() - t0) / 1_000_000);
        return out;
    }

    /** What catalog_card_link computes, recomputed here. */
    static String link(String prev, PgEditions.Link l) {
        String joined = String.join("|", prev, l.cardId().toString(), l.editionDn(), l.sha256(), HexFormat.of().formatHex(l.signature()), l.signingKeyId(),
                l.lakeSnapshotRef(), l.lakeProtection(), l.retainUntilMicros(), l.committedAtMicros(), l.lakeFilesJson());
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void problem(List<Map<String, Object>> problems, String kind, PgEditions.Link l, String detail) {
        if (problems.size() >= MAX_PROBLEMS) {
            return;
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", kind);
        p.put("seq", l == null ? null : l.seq());
        p.put("edition", l == null ? null : l.editionDn());
        p.put("detail", detail);
        problems.add(p);
    }

    private static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return JSON.createArrayNode();
        }
    }
}
