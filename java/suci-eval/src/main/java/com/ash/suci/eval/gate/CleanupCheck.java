// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.gate;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * S12 §6 item 7's last clause: the test databases, buckets and volumes are removed. Lists what is left on the test PostgreSQL servers (every
 * database but {@code postgres} and the templates), on the test object store (buckets whose names the tests use: {@code suci-worm-},
 * {@code suci-plain-}, or any with "test" in it; ListBuckets signed with AWS Signature Version 4, so no SDK is needed), and the Docker volumes
 * the gate script listed (names with both "suci" and "test"). A store that cannot be asked is said so, and counts against the item.
 */
public final class CleanupCheck {

    /** What was left, and what could not be checked (each one sentence). */
    public record Result(Map<String, List<String>> left, List<String> notChecked, List<String> notes) {
        public boolean clean() {
            return left.values().stream().allMatch(List::isEmpty) && notChecked.isEmpty();
        }
    }

    private static final Pattern TEST_BUCKET = Pattern.compile("^suci-(worm|plain)-.*|.*test.*");
    private static final Pattern TEST_VOLUME = Pattern.compile("(?i).*(suci.*test|test.*suci).*");

    private CleanupCheck() {
    }

    /**
     * @param databases JDBC URLs of the test servers (blank ones skipped), with one user and password
     * @param s3        the test object store's endpoint, access key and secret (null endpoint: not configured, noted and not counted)
     * @param volumes   the file of Docker volume names the script wrote (null: Docker is not on this machine, noted)
     */
    public static Result check(List<String> databases, String user, String password, String s3, String s3Key, String s3Secret, Path volumes) {
        Map<String, List<String>> left = new LinkedHashMap<>();
        List<String> notChecked = new ArrayList<>(), notes = new ArrayList<>();
        for (String url : databases) {
            if (url == null || url.isBlank()) {
                continue;
            }
            try (Connection c = DriverManager.getConnection(url, user, password); Statement st = c.createStatement();
                    ResultSet rs = st.executeQuery("SELECT datname FROM pg_database WHERE datname NOT IN ('postgres', 'template0', 'template1') ORDER BY 1")) {
                List<String> names = new ArrayList<>();
                while (rs.next()) {
                    names.add(rs.getString(1));
                }
                left.put("databases on " + url, names);
            } catch (Exception e) {
                notChecked.add("The databases on " + url + " could not be listed: " + e.getMessage());
            }
        }
        if (s3 == null || s3.isBlank()) {
            notes.add("No test object store is configured (SUCI_TEST_S3_ENDPOINT), so no bucket was looked for.");
        } else {
            try {
                left.put("buckets on " + s3, listBuckets(URI.create(s3), s3Key, s3Secret).stream().filter(b -> TEST_BUCKET.matcher(b).matches()).toList());
            } catch (Exception e) {
                notChecked.add("The buckets on " + s3 + " could not be listed: " + e.getMessage());
            }
        }
        if (volumes == null || !Files.isRegularFile(volumes)) {
            notes.add("No Docker volume list was given (no Docker on this machine), so no volume was looked for.");
        } else {
            try {
                left.put("docker volumes", Files.readAllLines(volumes, StandardCharsets.UTF_8).stream().map(String::strip)
                        .filter(v -> TEST_VOLUME.matcher(v).matches()).toList());
            } catch (IOException e) {
                notChecked.add("The Docker volume list could not be read: " + e.getMessage());
            }
        }
        return new Result(left, List.copyOf(notChecked), List.copyOf(notes));
    }

    /** ListBuckets, signed with Signature Version 4 for region us-east-1 (what MinIO and the test store accept). */
    static List<String> listBuckets(URI endpoint, String key, String secret) throws Exception {
        if (key == null || secret == null) {
            throw new IllegalArgumentException("its access key and secret are not set");
        }
        String host = endpoint.getHost() + (endpoint.getPort() > 0 ? ":" + endpoint.getPort() : "");
        ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
        String amzDate = now.format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")), day = amzDate.substring(0, 8);
        String empty = hex(MessageDigest.getInstance("SHA-256").digest(new byte[0]));
        String signed = "host;x-amz-content-sha256;x-amz-date";
        String canonical = "GET\n/\n\nhost:" + host + "\nx-amz-content-sha256:" + empty + "\nx-amz-date:" + amzDate + "\n\n" + signed + "\n" + empty;
        String scope = day + "/us-east-1/s3/aws4_request";
        String toSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
                + hex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        byte[] k = hmac(("AWS4" + secret).getBytes(StandardCharsets.UTF_8), day);
        k = hmac(hmac(hmac(k, "us-east-1"), "s3"), "aws4_request");
        String auth = "AWS4-HMAC-SHA256 Credential=" + key + "/" + scope + ", SignedHeaders=" + signed + ", Signature=" + hex(hmac(k, toSign));
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(endpoint.resolve("/")).timeout(Duration.ofSeconds(20)).header("x-amz-date", amzDate)
                .header("x-amz-content-sha256", empty).header("Authorization", auth).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IllegalStateException("the store answered HTTP " + r.statusCode());
        }
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("<Name>([^<]*)</Name>").matcher(r.body());
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    private static byte[] hmac(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    private static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }
}
