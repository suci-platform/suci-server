// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.core.identity;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The short-lived HS256 tokens the console sends with every call (as Drishti's console mints them): header {@code {"alg":"HS256"}},
 * claims {@code sub}, {@code roles}, {@code exp}. Only HS256 is accepted (no {@code none}, no algorithm switching). JDK only.
 */
public final class Tokens {

    /** A verified token. */
    public record Claims(String subject, List<String> roles, Instant expires) {
        public Claims {
            roles = List.copyOf(roles);
        }

        public boolean isService() {
            return roles.contains("service");
        }
    }

    private static final Pattern SUB = Pattern.compile("\"sub\"\\s*:\\s*\"([^\"\\\\]{1,200})\"");
    private static final Pattern EXP = Pattern.compile("\"exp\"\\s*:\\s*(\\d{1,12})");
    private static final Pattern ROLES = Pattern.compile("\"roles\"\\s*:\\s*\\[([^\\]]*)]");
    private static final Pattern ALG = Pattern.compile("\"alg\"\\s*:\\s*\"HS256\"");

    private Tokens() {
    }

    /** Mints a token (tests and tools; the console mints its own). */
    public static String mint(String subject, List<String> roles, Instant expires, byte[] secret) {
        String header = b64("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        StringBuilder r = new StringBuilder();
        for (String role : roles) {
            r.append(r.isEmpty() ? "" : ",").append('"').append(role.replace("\"", "")).append('"');
        }
        String claims = b64(("{\"sub\":\"" + subject.replace("\"", "") + "\",\"roles\":[" + r + "],\"exp\":" + expires.getEpochSecond() + "}")
                .getBytes(StandardCharsets.UTF_8));
        return header + "." + claims + "." + b64(sign(header + "." + claims, secret));
    }

    /** The claims of a genuine, unexpired HS256 token; empty otherwise. */
    public static Optional<Claims> verify(String token, byte[] secret, Instant now) {
        if (token == null) {
            return Optional.empty();
        }
        String[] p = token.split("\\.");
        if (p.length != 3) {
            return Optional.empty();
        }
        try {
            byte[] sig = Base64.getUrlDecoder().decode(p[2]);
            if (!MessageDigest.isEqual(sig, sign(p[0] + "." + p[1], secret))) {
                return Optional.empty();
            }
            String header = new String(Base64.getUrlDecoder().decode(p[0]), StandardCharsets.UTF_8);
            String body = new String(Base64.getUrlDecoder().decode(p[1]), StandardCharsets.UTF_8);
            Matcher sub = SUB.matcher(body), exp = EXP.matcher(body), roles = ROLES.matcher(body);
            if (!ALG.matcher(header).find() || !sub.find() || !exp.find()) {
                return Optional.empty();
            }
            Instant expires = Instant.ofEpochSecond(Long.parseLong(exp.group(1)));
            if (!expires.isAfter(now)) {
                return Optional.empty();
            }
            List<String> rs = new ArrayList<>();
            if (roles.find()) {
                for (String s : roles.group(1).split(",")) {
                    String t = s.strip();
                    if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
                        rs.add(t.substring(1, t.length() - 1));
                    }
                }
            }
            return Optional.of(new Claims(sub.group(1), rs, expires));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static byte[] sign(String data, byte[] secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.US_ASCII));
        } catch (java.security.GeneralSecurityException e) {
            throw new IdentityException("HMAC-SHA256 is not available", e);
        }
    }

    private static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
}
