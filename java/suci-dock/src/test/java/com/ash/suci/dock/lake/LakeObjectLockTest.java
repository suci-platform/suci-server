// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.lake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DefaultRetention;
import software.amazon.awssdk.services.s3.model.ObjectLockConfiguration;
import software.amazon.awssdk.services.s3.model.ObjectLockEnabled;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.ObjectLockRule;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * Object Lock against a real store that enforces it (SUCI_TEST_S3_ENDPOINT, e.g. MinIO; SUCI_TEST_S3_ACCESS_KEY, SUCI_TEST_S3_SECRET_KEY):
 * an Edition's files, once locked in compliance mode, cannot be deleted or replaced, even with the store's root credentials.
 */
@EnabledIfEnvironmentVariable(named = "SUCI_TEST_S3_ENDPOINT", matches = ".+")
class LakeObjectLockTest {

    static final String ENDPOINT = System.getenv("SUCI_TEST_S3_ENDPOINT");
    static S3Client root;
    static String locked;
    static String plain;

    @BeforeAll
    static void buckets() {
        System.setProperty("aws.accessKeyId", System.getenv("SUCI_TEST_S3_ACCESS_KEY"));
        System.setProperty("aws.secretAccessKey", System.getenv("SUCI_TEST_S3_SECRET_KEY"));
        root = S3Client.builder().endpointOverride(URI.create(ENDPOINT)).region(Region.US_EAST_1).forcePathStyle(true).build();
        locked = "suci-worm-" + UUID.randomUUID().toString().substring(0, 8);
        plain = "suci-plain-" + UUID.randomUUID().toString().substring(0, 8);
        root.createBucket(b -> b.bucket(locked).objectLockEnabledForBucket(true));
        root.putObjectLockConfiguration(b -> b.bucket(locked).objectLockConfiguration(ObjectLockConfiguration.builder()
                .objectLockEnabled(ObjectLockEnabled.ENABLED).rule(ObjectLockRule.builder().defaultRetention(DefaultRetention.builder()
                        .mode(ObjectLockRetentionMode.COMPLIANCE).days(1).build()).build()).build()));
        root.createBucket(b -> b.bucket(plain));
    }

    /**
     * The plain bucket goes with everything in it. The locked one cannot go until its objects' retention ends (compliance mode: not even the
     * store's root can shorten it), so it is kept as short as the test allows: the bucket's default of 1 day, the least a default can be, and
     * an explicit retention just past it; the R2 gate reports such buckets with their expiry and counts the rest as left behind.
     */
    @AfterAll
    static void dropPlainBucket() {
        if (root == null || plain == null) {
            return;
        }
        try {
            root.listObjectVersionsPaginator(b -> b.bucket(plain)).forEach(page -> {
                page.versions().forEach(v -> root.deleteObject(d -> d.bucket(plain).key(v.key()).versionId(v.versionId())));
                page.deleteMarkers().forEach(m -> root.deleteObject(d -> d.bucket(plain).key(m.key()).versionId(m.versionId())));
            });
            root.deleteBucket(b -> b.bucket(plain));
        } finally {
            root.close();
        }
    }

    /** The shortest explicit retention above the bucket's 1-day default (a compliance retention is never shortened, so it cannot be less). */
    static final Duration RETAIN = Duration.ofDays(1).plusMinutes(10);

    static Map<String, String> options() {
        return Map.of("lake.s3.endpoint", ENDPOINT, "lake.s3.region", "us-east-1", "lake.s3.path-style", "true");
    }

    @ParameterizedTest
    @ValueSource(strings = {"delta", "iceberg"})
    void lockedFilesCannotBeDeletedOrReplacedEvenByTheStoresRoot(String format, @TempDir Path tmp) throws Exception {
        LakeEditions lake = new LakeEditions("s3://" + locked + "/lake-" + format, format, tmp.resolve("work"), options());
        var store = lake.files().storeLock();
        assertTrue(store.objectLock(), store.toString());
        assertEquals("COMPLIANCE", store.defaultMode());
        assertEquals(1, store.defaultDays());

        UUID lib = UUID.randomUUID();
        String card = UUID.randomUUID().toString();
        LakeEditions.Appended a = lake.appendFiles(lib, LakeEditionsTest.row(card, 1));
        assertTrue(lake.read(lib, card, a.version()).isPresent(), "the Edition is read back from the bucket");
        Instant until = Instant.now().plus(RETAIN).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        lake.files().protect(a.files(), until);
        LakeFiles.S3 s3 = (LakeFiles.S3) lake.files();
        for (String f : a.files()) {
            assertEquals(until, s3.retainedUntil(f), f);
            String key = "lake-" + format + "/" + f;
            String version = root.headObject(h -> h.bucket(locked).key(key)).versionId();
            assertNotNull(version);
            S3Exception refused = assertThrows(S3Exception.class, () -> root.deleteObject(d -> d.bucket(locked).key(key).versionId(version)), f);
            assertTrue(refused.statusCode() == 403 || refused.statusCode() == 400, f + ": " + refused.awsErrorDetails().errorCode());
            System.out.println("refused delete: " + refused.statusCode() + " " + refused.awsErrorDetails().errorCode() + " " + refused.awsErrorDetails().errorMessage());
            assertThrows(S3Exception.class, () -> root.putObjectRetention(r -> r.bucket(locked).key(key).versionId(version)
                    .retention(x -> x.mode(ObjectLockRetentionMode.COMPLIANCE).retainUntilDate(Instant.now().plusSeconds(60)))), "retention is never shortened");
            // an "overwrite" only adds a newer version: the locked original stays, byte for byte
            String before = s3.facts(f).orElseThrow().sha256();
            root.putObject(p -> p.bucket(locked).key(key), RequestBody.fromString("tampered"));
            assertEquals(before, LakeFiles.sha256(root.getObject(g -> g.bucket(locked).key(key).versionId(version)), new long[1]), f);
            assertFalse(before.equals(s3.facts(f).orElseThrow().sha256()), "the audit sees the newer version differs");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"delta", "iceberg"})
    void aBucketWithoutObjectLockSaysSo(String format, @TempDir Path tmp) {
        LakeEditions lake = new LakeEditions("s3://" + plain + "/lake-" + format, format, tmp.resolve("work"), options());
        assertFalse(lake.files().storeLock().objectLock());
        UUID lib = UUID.randomUUID();
        LakeEditions.Appended a = lake.appendFiles(lib, LakeEditionsTest.row(UUID.randomUUID().toString(), 1));
        assertThrows(LakeEditionException.class, () -> lake.files().protect(a.files(), Instant.now().plusSeconds(3600)));
    }
}
