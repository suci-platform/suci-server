// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.trust.sign;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;

/**
 * A node's signing key in a local file (development, and the stand-in until a KMS or HSM signs for the node): created on first use,
 * readable by the server's user only. Each node has its own key; the public halves are published in the catalogue, so any node verifies
 * what any other signed, and no private key is ever shared.
 */
public final class SigningKeyFile {

    private static final String HEADER = "# Sūci node signing key (" + SigningKey.ALGORITHMS + "). Private: never copy, never commit.";

    private SigningKeyFile() {
    }

    /** The key in {@code file}, made (and the file written, owner-only) when there is none. */
    public static SigningKey loadOrCreate(Path file) {
        try {
            if (Files.exists(file)) {
                return read(file);
            }
            Files.createDirectories(file.toAbsolutePath().getParent());
            SigningKey k = SigningKey.generate();
            String body = HEADER + "\n" + Base64.getEncoder().encodeToString(k.encoded()) + "\n";
            try {
                Files.writeString(file, body, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (FileAlreadyExistsException raced) {
                return read(file);                                   // another start made it first: use that one
            }
            try {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException notPosix) {
                // Windows: the folder's ACL protects it
            }
            return k;
        } catch (IOException e) {
            throw new SigningException("cannot read or write the signing key file " + file + ": " + e.getMessage(), e);
        }
    }

    private static SigningKey read(Path file) throws IOException {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (!line.isBlank() && !line.startsWith("#")) {
                return SigningKey.decode(Base64.getDecoder().decode(line.strip()));
            }
        }
        throw new SigningException("the signing key file " + file + " holds no key");
    }
}
