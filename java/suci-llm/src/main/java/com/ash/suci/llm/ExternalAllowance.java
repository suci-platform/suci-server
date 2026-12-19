// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.llm;

import com.ash.suci.llm.LlmGateway.Residency;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;

/**
 * The owner's signed allowance for external providers. Under the production profile a provider of residency {@code external} is refused
 * unless {@code suci.llm.allow-external} is true and {@code suci.llm.allow-external-signature} is the owner's Ed25519 signature (base64)
 * over {@link #statement}, checked with the public key in {@code suci.llm.owner-public-key-file} (X.509, PEM or base64). The statement
 * names each external provider with its URL and model, so a signature never covers a provider the owner did not see.
 */
public final class ExternalAllowance {

    private ExternalAllowance() {
    }

    /** What the owner signs: one line per external provider, sorted by name. */
    public static String statement(LlmSettings s) {
        StringBuilder b = new StringBuilder("suci-llm/allow-external/1\n");
        s.providers().stream().filter(p -> p.residency() == Residency.EXTERNAL).sorted(Comparator.comparing(LlmSettings.Provider::name))
                .forEach(p -> b.append(p.name()).append(' ').append(p.baseUrl()).append(p.path()).append(' ').append(p.model()).append('\n'));
        return b.toString();
    }

    /** Null when the allowance holds; otherwise why not, in one sentence. */
    public static String refusal(LlmSettings s) {
        List<String> names = s.providers().stream().filter(p -> p.residency() == Residency.EXTERNAL).map(LlmSettings.Provider::name).toList();
        String which = "the external provider" + (names.size() == 1 ? " " : "s ") + String.join(", ", names);
        if (!s.allowExternal()) {
            return which + " is refused in production unless " + LlmSettings.ALLOW_EXTERNAL + " is true and signed by the owner";
        }
        if (s.allowExternalSignature() == null || s.ownerPublicKeyFile() == null) {
            return which + " needs the owner's signature (allow-external-signature) and public key (owner-public-key-file)";
        }
        try {
            PublicKey key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(pem(Files.readString(Path.of(s.ownerPublicKeyFile())))));
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(key);
            v.update(statement(s).getBytes(StandardCharsets.UTF_8));
            if (!v.verify(Base64.getDecoder().decode(s.allowExternalSignature().strip()))) {
                return "the owner's signature does not cover " + which + " as configured";
            }
            return null;
        } catch (java.io.IOException e) {
            return "the owner's public key file " + s.ownerPublicKeyFile() + " cannot be read";
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return "the owner's signature or public key for " + which + " is not valid Ed25519";
        }
    }

    private static byte[] pem(String text) {
        String body = text.replaceAll("-----(BEGIN|END) PUBLIC KEY-----", "").replaceAll("\\s", "");
        return Base64.getDecoder().decode(body);
    }
}
