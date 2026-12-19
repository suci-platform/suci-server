// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.app.editions;

import com.ash.suci.core.keys.Envelope;
import com.ash.suci.core.keys.KeyChecks;
import com.ash.suci.core.keys.KeyException;
import com.ash.suci.core.keys.LocalMasterKey;
import com.ash.suci.core.keys.MasterKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * A key ring's master key by provider and reference. LOCAL (development, and the stand-in for a KMS): a 256-bit key in
 * {@code <keys dir>/<reference>.key}, made on first use, readable by the server's user only; every node of a cluster must see the same
 * folder. KMS and HSM rings need a client for the bank's device (AWS KMS, Azure Key Vault, Google Cloud KMS, PKCS#11), which this release
 * does not yet include: such a ring is refused by name, never silently treated as local.
 */
public final class LocalMasterKeys implements BiFunction<String, String, MasterKey> {

    private static final Pattern REF = Pattern.compile("[a-z0-9][a-z0-9._-]{0,62}");
    private final Path dir;
    private final KeyChecks checks;
    private final ConcurrentHashMap<String, MasterKey> loaded = new ConcurrentHashMap<>();

    public LocalMasterKeys(Path dir) {
        this(dir, KeyChecks.NONE);
    }

    /**
     * {@code checks}: the fingerprints kept on the key rings. A key file is made only for a ring no node has used yet; a node without
     * the file, or with another key in it, is refused (it would wrap data keys nobody else can open, or fail to open everyone else's).
     */
    public LocalMasterKeys(Path dir, KeyChecks checks) {
        this.dir = dir;
        this.checks = checks;
    }

    @Override
    public MasterKey apply(String provider, String ref) {
        if (!"LOCAL".equals(provider)) {
            throw new KeyException("key ring provider " + provider + " (" + ref + ") needs a " + provider
                    + " client, which this release does not include: use a LOCAL ring until the KMS/HSM adapters arrive");
        }
        if (!REF.matcher(ref).matches()) {
            throw new KeyException("a LOCAL master key reference is a file name ([a-z0-9._-], up to 63): " + ref);
        }
        return loaded.computeIfAbsent(ref, this::load);              // a refusal is not kept: the next use reads the folder again
    }

    private MasterKey load(String ref) {
        Path file = dir.resolve(ref + ".key");
        var expected = checks.expected(ref);
        if (expected.isPresent() && !Files.exists(file)) {
            throw new KeyException("the LOCAL master key '" + ref + "' was made on another node and this node does not have it (" + file
                    + "): every node must share the same keys folder (or KMS). Copy the file from the node that made it; never make a new one");
        }
        LocalMasterKey key = new LocalMasterKey(ref, readOrCreate(file));
        String mine = key.checkValue();
        String recorded = expected.orElseGet(() -> checks.record(ref, mine));
        if (!recorded.equals(mine)) {
            throw new KeyException("this node's master key file " + file + " is not the key ring's (fingerprint " + mine + ", the ring's "
                    + recorded + "): it would wrap keys no other node can open. Use the same keys folder (or KMS) on every node");
        }
        return key;
    }

    private static byte[] readOrCreate(Path file) {
        try {
            if (!Files.exists(file)) {
                Files.createDirectories(file.getParent());
                byte[] k = Envelope.newKey();
                try {
                    Files.writeString(file, "# Sūci LOCAL master key (development). Never copy, never commit.\n" + Base64.getEncoder().encodeToString(k) + "\n",
                            StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
                    try {
                        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                    } catch (UnsupportedOperationException notPosix) {
                        // the folder's ACL protects it
                    }
                    return k;
                } catch (FileAlreadyExistsException raced) {
                    // another node made it first: read theirs
                }
            }
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!line.isBlank() && !line.startsWith("#")) {
                    return Base64.getDecoder().decode(line.strip());
                }
            }
            throw new KeyException("the master key file " + file + " holds no key");
        } catch (IOException e) {
            throw new KeyException("cannot read the master key file " + file + ": " + e.getMessage(), e);
        }
    }
}
