// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.librarian;

import com.ash.suci.app.editions.EditionSettings;
import com.ash.suci.app.editions.LocalMasterKeys;
import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.MasterKey;
import com.ash.suci.persistence.PgEditionKeys;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The Librarian's keys (S14 §0, Fable's ruling 4), from a key ring's master key, so a copy of the database alone opens and confirms nothing.
 *
 * <ul>
 * <li><b>Sealed text.</b> Each answer has its own random data key; {@code question_enc} and {@code response_enc} are AES-256-GCM under it, bound
 * to the answer and the part ({@link #aad}); {@code key_enc} is the ring's id, then the key wrapped by the ring's master key, as a feed
 * subscription's {@code key_enc} is. Forgetting {@code key_enc} forgets the text even from an old backup.</li>
 * <li><b>The question's MAC.</b> HMAC-SHA-256 under a key derived from the master key (HKDF-SHA-256, label {@code librarian-question/1}),
 * named by {@code question_key_id} ({@code <ring>/librarian-question/1}), so a short or guessed question cannot be confirmed once its text is
 * forgotten, and the MAC stays checkable after the ring rotates. The prompt's hash ({@code request_sha256}) is an HMAC under the same key
 * with another prefix, since the prompt holds the question.</li>
 * </ul>
 * Thread-safe: no state of its own; the master keys are cached by {@link LocalMasterKeys}.
 */
@Component
public class LibrarianCrypto {

    static final String LABEL = "librarian-question";
    static final int LABEL_VERSION = 1;

    private final DataSource ds;
    private final BiFunction<String, String, MasterKey> masters;

    @Autowired
    public LibrarianCrypto(DataSource ds, EditionSettings settings) {
        this(ds, new LocalMasterKeys(settings.keysDir(), PgEditionKeys.checks(ds)));
    }

    LibrarianCrypto(DataSource ds, BiFunction<String, String, MasterKey> masters) {
        this.ds = ds;
        this.masters = masters;
    }

    /** The question's MAC key and its name ({@code question_key_id}). Never printed. */
    public record MacKey(String keyId, byte[] key) {
        @Override
        public String toString() {
            return "MacKey[" + keyId + "]";
        }
    }

    /** A new answer's data key, and its sealed form for {@code key_enc}. Never printed. */
    public record DataKey(byte[] key, byte[] sealed) {
        @Override
        public String toString() {
            return "DataKey[]";
        }
    }

    private record Ring(String id, String provider, String ref) {
    }

    /** The MAC key of new answers: from the installation's ring, else the oldest active one (as the feed chooses). */
    public MacKey macKey() {
        Ring r = withConnection(LibrarianCrypto::current);
        return new MacKey(r.id() + "/" + LABEL + "/" + LABEL_VERSION, masters.apply(r.provider(), r.ref()).derive(LABEL + "/" + LABEL_VERSION));
    }

    /** The MAC key a recorded answer names; refused with one sentence when its ring is gone or the label is not one this server makes. */
    public MacKey macKey(String keyId) {
        String suffix = "/" + LABEL + "/" + LABEL_VERSION;
        if (keyId == null || !keyId.endsWith(suffix) || keyId.length() == suffix.length()) {
            throw new KeyException("the answer's question key is not one this server makes");
        }
        Ring r = withConnection(c -> ring(c, keyId.substring(0, keyId.length() - suffix.length())));
        return new MacKey(keyId, masters.apply(r.provider(), r.ref()).derive(LABEL + "/" + LABEL_VERSION));
    }

    /** {@code question_mac}: HMAC-SHA-256 (hex) of the question as asked. */
    public static String questionMac(MacKey k, String question) {
        return hmacHex(k.key(), "suci-librarian/question/1\n", question.getBytes(StandardCharsets.UTF_8));
    }

    /** How the prompt's hash is made ({@code LlmGateway.AnswerRequest.requestMac}): HMAC-SHA-256 (hex) under the question's key. */
    public static Function<byte[], String> requestMac(MacKey k) {
        byte[] key = k.key().clone();
        return data -> hmacHex(key, "suci-librarian/request/1\n", data);
    }

    /** A new data key, wrapped by the current ring's master key. */
    public DataKey newKey() {
        Ring r = withConnection(LibrarianCrypto::current);
        byte[] key = Envelope.newKey();
        byte[] wrapped = masters.apply(r.provider(), r.ref()).wrap(key);
        byte[] id = r.id().getBytes(StandardCharsets.UTF_8);
        if (id.length > 255) {
            throw new KeyException("a key ring id is too long for the Librarian");
        }
        return new DataKey(key, ByteBuffer.allocate(1 + id.length + wrapped.length).put((byte) id.length).put(id).put(wrapped).array());
    }

    /** The data key of a recorded answer, unwrapped from its {@code key_enc}. */
    public byte[] openKey(byte[] sealed) {
        if (sealed == null || sealed.length < 2) {
            throw new KeyException("the answer has no key");
        }
        int n = sealed[0] & 0xff;
        String ringId = new String(sealed, 1, n, StandardCharsets.UTF_8);
        Ring r = withConnection(c -> ring(c, ringId));
        return masters.apply(r.provider(), r.ref()).unwrap(Arrays.copyOfRange(sealed, 1 + n, sealed.length));
    }

    /** What a sealed part is bound to: the answer and the part ({@code question} or {@code response}). */
    static String aad(String part, UUID answerId) {
        return "suci-librarian/" + part + "/" + answerId;
    }

    public static byte[] seal(byte[] key, String part, UUID answerId, String plain) {
        return Envelope.seal(key, plain.getBytes(StandardCharsets.UTF_8), aad(part, answerId));
    }

    public static String open(byte[] key, String part, UUID answerId, byte[] sealed) {
        return new String(Envelope.open(key, sealed, aad(part, answerId)), StandardCharsets.UTF_8);
    }

    private static Ring current(Connection c) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT ring_id, provider, master_ref FROM key_rings WHERE active "
                + "ORDER BY nlevel(scope_path), created_at, ring_id LIMIT 1"); ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new KeyException("there is no key ring to seal the Librarian's answers with");
            }
            return new Ring(rs.getString(1), rs.getString(2), rs.getString(3));
        }
    }

    private static Ring ring(Connection c, String id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT ring_id, provider, master_ref FROM key_rings WHERE ring_id = ?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new KeyException("the key ring of this answer is gone");
                }
                return new Ring(rs.getString(1), rs.getString(2), rs.getString(3));
            }
        }
    }

    @FunctionalInterface
    private interface Read<T> {
        T run(Connection c) throws SQLException;
    }

    private <T> T withConnection(Read<T> read) {
        try (Connection c = ds.getConnection()) {
            return read.run(c);
        } catch (SQLException e) {
            throw new IllegalStateException("The key rings could not be read.", e);
        }
    }

    private static String hmacHex(byte[] key, String prefix, byte[] data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            m.update(prefix.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(m.doFinal(data));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
