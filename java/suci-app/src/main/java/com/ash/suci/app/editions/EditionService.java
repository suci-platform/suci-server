// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.editions;

import com.ash.suci.app.api.ErrorCode;
import com.ash.suci.app.api.SuciException;
import com.ash.suci.core.CallNumber;
import com.ash.suci.core.keys.EditionKey;
import com.ash.suci.core.keys.EditionKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.Protection;
import com.ash.suci.dock.lake.LakeEditions;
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
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Editions, written and read (Sprint 3: F-LAKE-01/02, F-TRU-01, F-PRIV-01). Publishing an Edition:
 * <ol>
 * <li>decides its protection from the node's encryption policy (personal data is always encrypted);</li>
 * <li>hashes the document (SHA-256) and, under ENVELOPE, seals it with a new AES-256-GCM data key, bound to its name and key id;</li>
 * <li>signs a manifest (Call Number, version, hashes of the document and of what is stored, size, protection, key, window, who acquired it)
 * with this node's composite key, ML-DSA-65 and Ed25519;</li>
 * <li>appends the sealed Edition, manifest and signature to its Library's {@code suci_editions} table in the lake, and records its card
 * with the lake version, alone in the cluster for that Library (the catalogue's commit coordinator).</li>
 * </ol>
 * Reading checks everything again before a byte leaves: the card and the lake agree, the signature holds, the stored bytes and then the
 * opened document have the signed hashes. Anything wrong is refused, never served.
 */
public final class EditionService {

    public static final String PURPOSE = "suci-edition/1";
    public static final Set<String> CLASSIFICATIONS = Set.of("PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A document to publish as the next Edition of a Volume. */
    public record Upload(byte[] content, String contentType, String fileName, Instant effectiveAt, Instant expiresAt, boolean encrypt,
            boolean personalData, String subject, String classification) {
    }

    /** One check of an Edition and what it found. */
    public record Check(String name, boolean ok, String detail) {
    }

    /** An Edition's document, checked. */
    public record Opened(byte[] content, String contentType, String fileName, PgEditions.Card card) {
    }

    private final PgEditions editions;
    private final EditionKeys keys;
    private final LakeEditions lake;
    private final SigningKey signer;
    private final String nodeId;
    private final long maxBytes;
    private final Clock clock;
    private final com.ash.suci.persistence.PgLakeProtection protections;
    private volatile LakeFiles.StoreLock storeLock;
    private volatile Instant storeLockAt = Instant.EPOCH;

    public EditionService(PgEditions editions, EditionKeys keys, LakeEditions lake, SigningKey signer, String nodeId, long maxBytes, Clock clock,
            com.ash.suci.persistence.PgLakeProtection protections) {
        this.protections = protections;
        this.editions = editions;
        this.keys = keys;
        this.lake = lake;
        this.signer = signer;
        this.nodeId = nodeId;
        this.maxBytes = maxBytes;
        this.clock = clock;
    }

    /** One Edition of a group commit: what {@code row(version)} made, kept for its card. */
    private abstract static class Pending implements PgEditions.Grouped {
        Map<String, Object> row;
        String editionDn, manifest;
        byte[] signature;
        Instant retainUntil;
        boolean objectLocked;
    }

    /** What the lake said of a group's commit: its version, and its files (each with size and hash) as every card of it records them. */
    private record Committed(long version, String filesJson) {
    }

    /**
     * A group's single lake commit. The data file holds every Edition of the group, so it is protected for the longest retention any
     * of them needs (Object Lock), or made read-only on a folder.
     */
    private Committed commitToLake(UUID libraryId, List<PgEditions.Grouped> group) {
        List<Map<String, Object>> rows = new ArrayList<>();
        Instant retain = null;
        boolean anyLock = false;
        for (PgEditions.Grouped g : group) {
            Pending p = (Pending) g;
            rows.add(p.row);
            anyLock |= p.objectLocked;
            if (p.retainUntil != null && (retain == null || p.retainUntil.isAfter(retain))) {
                retain = p.retainUntil;
            }
        }
        LakeEditions.Appended appended = lake.appendFiles(libraryId, rows);
        List<Map<String, Object>> lakeFiles = new ArrayList<>();
        for (String f : appended.files()) {
            LakeFiles.Facts facts = lake.files().facts(f).orElseThrow(() -> new LakeEditionException("the lake did not keep " + f));
            Map<String, Object> lf = new LinkedHashMap<>();
            lf.put("path", f);
            lf.put("bytes", facts.bytes());
            lf.put("sha256", facts.sha256());
            lakeFiles.add(lf);
        }
        if (anyLock || lake.files() instanceof LakeFiles.Local) {
            lake.files().protect(appended.files(), anyLock ? retain : null);      // locked in the store, or read-only on a folder
        }
        return new Committed(appended.version(), json(lakeFiles));
    }

    /** What the lake's store enforces (looked at again every five minutes). */
    public LakeFiles.StoreLock storeLock() {
        Instant now = clock.instant();
        LakeFiles.StoreLock s = storeLock;
        if (s == null || storeLockAt.isBefore(now.minusSeconds(300))) {
            s = lake.files().storeLock();
            storeLock = s;
            storeLockAt = now;
        }
        return s;
    }

    public com.ash.suci.persistence.PgLakeProtection protections() {
        return protections;
    }

    public LakeEditions lake() {
        return lake;
    }

    public PgEditions store() {
        return editions;
    }

    public long maxBytes() {
        return maxBytes;
    }

    public PgEditions.Volume volume(CallNumber at) {
        return editions.volume(at).orElseThrow(() -> new SuciException(ErrorCode.NOT_FOUND, "there is no Volume " + at));
    }

    public Optional<PgEditions.Card> card(UUID cardId) {
        return editions.card(cardId);
    }

    public List<PgEditions.Card> cards(UUID volumeId) {
        return editions.cards(volumeId);
    }

    public boolean readerSees(UUID cardId) {
        return editions.readerSees(cardId);
    }

    /** The Edition a reader sees of a document as of (validAt, knownAt) by the Time Machine's rule (S14 §5); empty when none. */
    public java.util.Optional<UUID> readerEditionAt(UUID volumeId, Instant validAt, Instant knownAt) {
        return editions.readerEditionAt(volumeId, validAt, knownAt);
    }

    /** Publishes the next Edition of {@code volume}, acquired by {@code who}. */
    public PgEditions.Card publish(String who, PgEditions.Volume volume, Upload given) {
        return publish(who, volume, given, (c, card) -> {
        });
    }

    /** As {@link #publish(String, PgEditions.Volume, Upload)}, recording {@code after} in the card's transaction (the Dock's saga). */
    public PgEditions.Card publish(String who, PgEditions.Volume volume, Upload given, PgEditions.AfterCard after) {
        Upload u = new Upload(given.content(), given.contentType(), given.fileName(), micros(given.effectiveAt()), micros(given.expiresAt()),
                given.encrypt(), given.personalData(), given.subject(), given.classification());   // as PostgreSQL keeps them, so the card matches
        if (u.content() == null || u.content().length == 0) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "an Edition needs a document: the request body was empty");
        }
        if (u.content().length > maxBytes) {
            throw new SuciException(ErrorCode.TOO_LARGE, "an Edition may hold up to " + maxBytes + " bytes; this one has " + u.content().length);
        }
        String classification = u.classification() == null || u.classification().isBlank() ? "INTERNAL" : u.classification().strip().toUpperCase();
        if (!CLASSIFICATIONS.contains(classification)) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "classification is one of " + new java.util.TreeSet<>(CLASSIFICATIONS) + ": " + u.classification());
        }
        if (u.effectiveAt() != null && u.expiresAt() != null && !u.expiresAt().isAfter(u.effectiveAt())) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "an Edition expires after it takes effect");
        }
        if (u.personalData() && (u.subject() == null || u.subject().isBlank())) {
            throw new SuciException(ErrorCode.BAD_REQUEST, "personal data names its data subject (subject=...), so it can be erased with them");
        }
        CallNumber at = volume.callNumber();
        Protection protection;
        try {
            protection = keys.decide(at, u.encrypt(), u.personalData());
        } catch (KeyException e) {
            throw new SuciException(ErrorCode.BAD_REQUEST, e.getMessage());
        }
        var writeProtection = protections.at(at);
        boolean objectLock = writeProtection.mode() == com.ash.suci.persistence.PgLakeProtection.Mode.OBJECT_LOCK;
        if (objectLock && !storeLock().objectLock()) {
            throw new SuciException(ErrorCode.CONFLICT, at + " requires Object Lock (set at " + String.join("; ", writeProtection.requiredAt())
                    + "), and the lake's store has none: " + storeLock().detail());
        }
        String sha256 = sha256(u.content());
        UUID cardId = UUID.randomUUID();
        try {
            // the data key is made before the Library's lock is taken: nothing under the lock waits for another database connection
            EditionKey key = protection == Protection.NONE ? null
                    : u.personalData() ? keys.subjectKey(u.subject().strip(), at) : keys.newEditionKey(at);
            final EditionKey k = key;
            final String cls = classification;
            final Protection prot = protection;
            final var wp = writeProtection;
            final boolean lock = objectLock;
            final String sha = sha256;
            PgEditions.Grouped pending = new Pending() {
                @Override
                public long bytes() {
                    return u.content().length * 4L / 3 + 8192;           // base64 of the document, and its manifest
                }

                @Override
                public void row(int version) {
                    String dn = at + "@" + version;
                    byte[] stored = k == null ? u.content() : Envelope.seal(k.dataKey(), u.content(), aad(dn, k.keyId()));
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("v", 1);
                    m.put("card", cardId.toString());
                    m.put("edition", dn);
                    m.put("volume", at.toString());
                    m.put("version", version);
                    m.put("sha256", sha);
                    m.put("storedSha256", sha256(stored));
                    m.put("size", (long) u.content().length);
                    m.put("contentType", blankToNull(u.contentType()));
                    m.put("fileName", blankToNull(u.fileName()));
                    m.put("protection", prot.name());
                    m.put("key", k == null ? null : k.keyId());
                    m.put("effectiveAt", u.effectiveAt() == null ? null : u.effectiveAt().toString());
                    m.put("expiresAt", u.expiresAt() == null ? null : u.expiresAt().toString());
                    m.put("classification", cls);
                    m.put("acquiredBy", who);
                    Instant signedAt = clock.instant();
                    // a whole second after: the store keeps retention to the second, and never before what the policy requires
                    retainUntil = lock ? signedAt.plus(Duration.ofDays(wp.retainDays())).truncatedTo(ChronoUnit.SECONDS).plusSeconds(1) : null;
                    objectLocked = lock;
                    m.put("lakeProtection", wp.mode().name());
                    m.put("retainUntil", retainUntil == null ? null : retainUntil.toString());
                    m.put("signedAt", signedAt.toString());
                    m.put("signedBy", nodeId);
                    m.put("signingKey", signer.keyId());
                    manifest = Canonical.json(m);
                    signature = signer.sign(PURPOSE, manifest.getBytes(StandardCharsets.UTF_8));
                    editionDn = dn;
                    row = new LinkedHashMap<>();
                    row.put("card_id", cardId.toString());
                    row.put("edition_dn", dn);
                    row.put("volume", at.toString());
                    row.put("version_num", version);
                    row.put("sha256", sha);
                    row.put("protection", prot.name());
                    row.put("key_id", k == null ? null : k.keyId());
                    row.put("manifest", manifest);
                    row.put("signature", Base64.getEncoder().encodeToString(signature));
                    row.put("payload", Base64.getEncoder().encodeToString(stored));
                }

                @Override
                public PgEditions.NewCard card(Object lakeSaid) {
                    Committed c = (Committed) lakeSaid;
                    String meta;
                    try {
                        Map<String, Object> collected = new LinkedHashMap<>();
                        collected.put("fileName", blankToNull(u.fileName()));
                        collected.put("contentType", blankToNull(u.contentType()));
                        collected.put("size", u.content().length);
                        collected.put("acquiredBy", who);
                        meta = JSON.writeValueAsString(collected);
                    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                        throw new IllegalStateException(e);
                    }
                    return new PgEditions.NewCard(cardId, editionDn, u.effectiveAt(), u.expiresAt(), sha, signature, signer.keyId(), manifest,
                            prot.name(), k == null ? null : k.keyId(), lake.format(), LakeEditions.ref(volume.libraryId(), c.version()),
                            cls, graphUri(editionDn), meta, wp.mode().name(), retainUntil, c.filesJson());
                }
            };
            return editions.commitGrouped(volume, pending, after, group -> commitToLake(volume.libraryId(), group));
        } catch (KeyException e) {
            throw new SuciException(ErrorCode.UNAVAILABLE, "the Edition's key could not be made: " + e.getMessage());
        } catch (LakeEditionException e) {
            throw new SuciException(ErrorCode.UNAVAILABLE, "the lake did not take the Edition: " + e.getMessage());
        } catch (IllegalStateException e) {
            if (e.getMessage() != null && e.getMessage().contains("needs Object Lock")) {      // the catalogue's own check: the policy changed meanwhile
                throw new SuciException(ErrorCode.CONFLICT, e.getMessage().replaceAll(".*suci: ", "").replaceAll("\\s*Where:.*", ""));
            }
            throw e;
        }
    }

    private static String json(Object o) {
        try {
            return JSON.writeValueAsString(o);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The Edition's document, after every check; refused when any fails. */
    public Opened open(PgEditions.Card card) {
        List<Check> checks = new ArrayList<>();
        byte[] plain = examine(card, true, checks);
        for (Check c : checks) {
            if (!c.ok()) {
                if ("shredded".equals(c.name())) {
                    throw new SuciException(ErrorCode.GONE, card.editionDn() + " was crypto-shredded: " + c.detail());
                }
                throw new SuciException(ErrorCode.INTEGRITY, card.editionDn() + " failed its " + c.name() + " check and is not served: " + c.detail());
            }
        }
        JsonNode m = manifest(card.signedManifest());
        return new Opened(plain, m.path("contentType").isTextual() ? m.get("contentType").asText() : null,
                m.path("fileName").isTextual() ? m.get("fileName").asText() : null, card);
    }

    /**
     * Every check, reported rather than thrown. With {@code openContent} false the document itself is not opened: the stored bytes'
     * hash is still checked, so an auditor (or anyone, after crypto-shredding) can prove the lake holds exactly what was signed.
     */
    public List<Check> verify(PgEditions.Card card, boolean openContent) {
        List<Check> checks = new ArrayList<>();
        examine(card, openContent, checks);
        return checks;
    }

    /**
     * The Edition's row: from the data file its card records (checked by size and hash first; the same cost however large the table
     * grows), else, for a card that records no files, by a scan of the table at the Edition's version.
     */
    private Optional<JsonNode> lakeRow(PgEditions.Card card) {
        if (card.lakeFilesJson() != null) {
            try {
                for (JsonNode f : JSON.readTree(card.lakeFilesJson())) {
                    String path = f.path("path").asText("");
                    if (path.endsWith(".parquet") && !path.contains("/_delta_log/") && f.has("sha256")) {
                        Optional<JsonNode> r = lake.readFile(card.cardId().toString(), path, f.path("bytes").asLong(), f.path("sha256").asText());
                        if (r.isPresent()) {
                            return r;
                        }
                    }
                }
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new LakeEditionException("the card's record of its lake files is not JSON: " + e.getOriginalMessage());
            }
        }
        return lake.read(card.libraryId(), card.cardId().toString(), LakeEditions.versionOf(card.lakeSnapshotRef()));
    }

    private byte[] examine(PgEditions.Card card, boolean openContent, List<Check> checks) {
        Optional<PgEditions.SigningKeyRow> signedBy = editions.signingKey(card.signingKeyId());
        boolean sigOk = signedBy.isPresent() && SigningKey.verify(new SigningKey.PublicKeys(signedBy.get().keyId(), signedBy.get().mlDsa(),
                signedBy.get().ed25519()), PURPOSE, card.signedManifest().getBytes(StandardCharsets.UTF_8), card.signature());
        checks.add(new Check("signature", sigOk, sigOk ? SigningKey.ALGORITHMS + " by " + card.signingKeyId() + " (node " + signedBy.get().nodeId() + ")"
                : signedBy.isEmpty() ? "the signing key " + card.signingKeyId() + " is not published" : "the signature does not match the manifest"));
        JsonNode m = manifest(card.signedManifest());
        String mismatch = cardMismatch(card, m);
        checks.add(new Check("manifest", mismatch == null, mismatch == null ? "the card says what was signed" : mismatch));
        Optional<JsonNode> row;
        try {
            row = lakeRow(card);
        } catch (com.ash.suci.dock.lake.LakeUnreadable e) {
            // not read is not changed: no integrity verdict; the caller may try again (the Dock does)
            throw new SuciException(ErrorCode.UNAVAILABLE, card.editionDn() + " could not be read from the lake just now: " + e.getMessage());
        } catch (RuntimeException e) {
            checks.add(new Check("lake", false, e.getMessage()));
            return null;
        }
        if (row.isEmpty()) {
            checks.add(new Check("lake", false, "the lake has no row for this Edition at " + card.lakeSnapshotRef()));
            return null;
        }
        JsonNode r = row.get();
        boolean same = card.signedManifest().equals(r.path("manifest").asText())
                && Base64.getEncoder().encodeToString(card.signature()).equals(r.path("signature").asText());
        checks.add(new Check("lake", same, same ? card.lakeFormat() + " " + card.lakeSnapshotRef() + " holds the signed manifest"
                : "the lake row's manifest or signature differs from the card"));
        byte[] stored;
        try {
            stored = Base64.getDecoder().decode(r.path("payload").asText());
        } catch (IllegalArgumentException e) {
            checks.add(new Check("stored", false, "the stored bytes are not readable"));
            return null;
        }
        boolean storedOk = sha256(stored).equals(m.path("storedSha256").asText());
        checks.add(new Check("stored", storedOk, storedOk ? stored.length + " stored bytes have the signed hash" : "the stored bytes were changed"));
        if (!openContent || !storedOk) {
            return null;
        }
        byte[] plain = stored;
        if ("ENVELOPE".equals(card.protection())) {
            if (keys.state(card.keyId()).filter("DESTROYED"::equals).isPresent()) {
                checks.add(new Check("shredded", false, "its key " + card.keyId() + " was destroyed; the stored bytes remain and can never be opened"));
                return null;
            }
            try {
                EditionKey key = keys.open(card.keyId());
                plain = Envelope.open(key.dataKey(), stored, aad(card.editionDn(), card.keyId()));
            } catch (KeyException e) {
                checks.add(new Check("opened", false, e.getMessage()));
                return null;
            }
        }
        boolean contentOk = sha256(plain).equals(card.sha256());
        checks.add(new Check("content", contentOk, contentOk ? "the document has its signed SHA-256" : "the opened document differs from what was signed"));
        return contentOk ? plain : null;
    }

    /** What differs between the card and the signed manifest, or null. */
    static String cardMismatch(PgEditions.Card card, JsonNode m) {
        Map<String, String[]> pairs = new LinkedHashMap<>();
        pairs.put("card", new String[] {card.cardId().toString(), m.path("card").asText(null)});
        pairs.put("edition", new String[] {card.editionDn(), m.path("edition").asText(null)});
        pairs.put("version", new String[] {String.valueOf(card.version()), m.path("version").asText(null)});
        pairs.put("sha256", new String[] {card.sha256(), m.path("sha256").asText(null)});
        pairs.put("protection", new String[] {card.protection(), m.path("protection").asText(null)});
        pairs.put("key", new String[] {card.keyId(), m.path("key").isNull() ? null : m.path("key").asText(null)});
        pairs.put("classification", new String[] {card.classification(), m.path("classification").asText(null)});
        pairs.put("signingKey", new String[] {card.signingKeyId(), m.path("signingKey").asText(null)});
        pairs.put("effectiveAt", new String[] {iso(card.effectiveAt()), m.path("effectiveAt").isNull() ? null : m.path("effectiveAt").asText(null)});
        pairs.put("expiresAt", new String[] {iso(card.expiresAt()), m.path("expiresAt").isNull() ? null : m.path("expiresAt").asText(null)});
        for (var e : pairs.entrySet()) {
            String a = e.getValue()[0], b = e.getValue()[1];
            boolean timeField = e.getKey().endsWith("At");
            if (timeField ? !sameInstant(a, b) : !java.util.Objects.equals(a, b)) {
                return "the card's " + e.getKey() + " is " + a + " but " + b + " was signed";
            }
        }
        return null;
    }

    private static boolean sameInstant(String a, String b) {
        if (a == null || b == null) {
            return a == null && b == null;
        }
        return Instant.parse(a).equals(Instant.parse(b));
    }

    private static Instant micros(Instant i) {
        return i == null ? null : i.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    private static String iso(Instant i) {
        return i == null ? null : i.toString();
    }

    private static JsonNode manifest(String text) {
        try {
            return JSON.readTree(text);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return JSON.createObjectNode();
        }
    }

    /** Binds a sealed Edition to its name and key: moved under another name, it does not open. */
    static String aad(String editionDn, String keyId) {
        return "suci-edition:" + editionDn + ":" + keyId;
    }

    /** {@code urn:dn:} and the Edition's name, percent-encoded (RFC 3987): {@code urn:dn:cn=Basel%20III,ou=Credit%20Risk,o=Bank@3}. */
    public static String graphUri(String editionDn) {
        StringBuilder b = new StringBuilder("urn:dn:");
        for (byte x : editionDn.getBytes(StandardCharsets.UTF_8)) {
            int c = x & 0xff;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || "-._~,=@;".indexOf(c) >= 0) {
                b.append((char) c);
            } else {
                b.append('%').append(String.format("%02X", c));
            }
        }
        return b.toString();
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
