// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.lake;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectLockRetention;
import software.amazon.awssdk.services.s3.model.ObjectLockRetentionMode;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * The lake's files as write protection sees them: their size and SHA-256, and their protection. On an object store ({@code s3://}) a file
 * is locked in Object Lock's compliance mode until a date (nobody, not the bucket's owner nor the cloud's root account, can delete or
 * overwrite that version before then); on a local or mounted folder it is made read-only, and the audit trail (the files' hashes in the
 * catalogue) shows any change.
 */
public abstract sealed class LakeFiles implements AutoCloseable permits LakeFiles.Local, LakeFiles.S3 {

    /** A file's size and SHA-256 (lower-case hex). */
    public record Facts(String path, long bytes, String sha256) {
    }

    /** What the store itself enforces. */
    public record StoreLock(boolean objectLock, String defaultMode, Integer defaultDays, String detail) {
    }

    /**
     * For a lake root: a folder, or {@code s3://bucket/prefix} reached with {@code options} ({@code lake.s3.endpoint}, {@code lake.s3.region},
     * {@code lake.s3.path-style}; credentials from the AWS default chain).
     */
    public static LakeFiles of(String root, Map<String, String> options) {
        if (root.startsWith("s3://") || root.startsWith("s3a://")) {
            return new S3(root, options);
        }
        if (root.matches("^[A-Za-z][A-Za-z0-9+.-]+://.*") && !root.startsWith("file:")) {
            // Azure Blob immutability and Google Cloud Storage retention locks work alike; they come with those stores' support
            throw new LakeEditionException("write protection covers a folder or an S3 store (s3://) for now, not " + root.substring(0, root.indexOf(':')) + "://");
        }
        return new Local(Path.of(root.startsWith("file:") ? URI.create(root).getPath() : root).toAbsolutePath().normalize());
    }

    /** The file's size and hash; empty when it is not there. */
    public abstract Optional<Facts> facts(String path);

    /** Protects files: locked until {@code until} on an object store; read-only on a folder ({@code until} is then not enforced). */
    public abstract void protect(List<String> paths, Instant until);

    /** Whether Object Lock can be used, and the bucket's own default retention. */
    public abstract StoreLock storeLock();

    public abstract boolean exists(String path);

    public abstract byte[] read(String path) throws IOException;

    /** A path given by the lake (absolute, a URI, or relative) as relative to the root; null when it is outside the root. */
    public abstract String relative(String given);

    @Override
    public void close() {
    }

    static String sha256(InputStream in, long[] size) throws IOException {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            try (DigestInputStream di = new DigestInputStream(in, d)) {
                byte[] buf = new byte[1 << 16];
                long n = 0;
                for (int r; (r = di.read(buf)) > 0;) {
                    n += r;
                }
                size[0] = n;
            }
            return HexFormat.of().formatHex(d.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A folder on this machine (or a mounted share). */
    public static final class Local extends LakeFiles {
        private static final Set<PosixFilePermission> READ_ONLY = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.GROUP_READ);
        private final Path root;

        Local(Path root) {
            this.root = root;
        }

        private Path at(String path) {
            Path p = root.resolve(path).normalize();
            if (!p.startsWith(root)) {
                throw new LakeEditionException("outside the lake: " + path);
            }
            return p;
        }

        @Override
        public Optional<Facts> facts(String path) {
            long[] size = new long[1];
            try (InputStream in = Files.newInputStream(at(path))) {
                return Optional.of(new Facts(path, 0, sha256(in, size))).map(f -> new Facts(f.path(), size[0], f.sha256()));
            } catch (NoSuchFileException e) {
                return Optional.empty();
            } catch (IOException e) {
                throw new LakeEditionException("cannot read " + path + ": " + e.getMessage(), e);
            }
        }

        @Override
        public void protect(List<String> paths, Instant until) {
            for (String p : paths) {
                try {
                    Files.setPosixFilePermissions(at(p), READ_ONLY);
                } catch (UnsupportedOperationException ignored) {
                    at(p).toFile().setReadOnly();
                } catch (IOException e) {
                    throw new LakeEditionException("cannot make " + p + " read-only: " + e.getMessage(), e);
                }
            }
        }

        @Override
        public StoreLock storeLock() {
            return new StoreLock(false, null, null, "a folder (" + root + "): files are made read-only; Object Lock needs an object store");
        }

        @Override
        public boolean exists(String path) {
            return Files.isRegularFile(at(path));
        }

        @Override
        public byte[] read(String path) throws IOException {
            return Files.readAllBytes(at(path));
        }

        @Override
        public String relative(String given) {
            Path p = given.startsWith("file:") ? Path.of(URI.create(given.startsWith("file:/") && !given.startsWith("file://") ? "file://" + given.substring(5) : given))
                    : Path.of(given);
            p = p.isAbsolute() ? p.normalize() : root.resolve(p).normalize();
            return p.startsWith(root) ? root.relativize(p).toString().replace('\\', '/') : null;
        }
    }

    /** An S3 bucket (AWS, or any store speaking S3 with Object Lock: MinIO, Ceph, NetApp StorageGRID, Dell ECS, ...). */
    public static final class S3 extends LakeFiles {
        private final S3Client client;
        private final String bucket;
        private final String prefix;
        private final String scheme;

        S3(String root, Map<String, String> options) {
            URI u = URI.create(root);
            this.scheme = u.getScheme();
            this.bucket = u.getHost();
            String p = u.getPath() == null ? "" : u.getPath().replaceAll("^/+|/+$", "");
            this.prefix = p.isEmpty() ? "" : p + "/";
            String endpoint = options.getOrDefault("lake.s3.endpoint", "").strip();
            String region = options.getOrDefault("lake.s3.region", "").strip();
            S3ClientBuilder b = S3Client.builder().httpClientBuilder(Apache5HttpClient.builder().connectionTimeout(Duration.ofSeconds(10)))
                    .credentialsProvider(DefaultCredentialsProvider.builder().build())
                    .region(Region.of(region.isEmpty() ? "us-east-1" : region))
                    .forcePathStyle(Boolean.parseBoolean(options.getOrDefault("lake.s3.path-style", String.valueOf(!endpoint.isEmpty()))));
            if (!endpoint.isEmpty()) {
                b.endpointOverride(URI.create(endpoint));
            }
            this.client = b.build();
        }

        private String key(String path) {
            if (path.contains("..")) {
                throw new LakeEditionException("outside the lake: " + path);
            }
            return prefix + path;
        }

        @Override
        public Optional<Facts> facts(String path) {
            long[] size = new long[1];
            try (InputStream in = client.getObject(GetObjectRequest.builder().bucket(bucket).key(key(path)).build(), ResponseTransformer.toInputStream())) {
                String h = sha256(in, size);
                return Optional.of(new Facts(path, size[0], h));
            } catch (NoSuchKeyException e) {
                return Optional.empty();
            } catch (IOException | S3Exception e) {
                throw new LakeEditionException("cannot read " + path + " from the bucket: " + e.getMessage(), e);
            }
        }

        @Override
        public void protect(List<String> paths, Instant until) {
            for (String p : paths) {
                try {
                    client.putObjectRetention(r -> r.bucket(bucket).key(key(p))
                            .retention(ObjectLockRetention.builder().mode(ObjectLockRetentionMode.COMPLIANCE).retainUntilDate(until).build()));
                } catch (S3Exception e) {
                    throw new LakeEditionException("cannot lock " + p + " until " + until + ": " + e.getMessage(), e);
                }
            }
        }

        /** The retention a file's current version carries (null: none). */
        public Instant retainedUntil(String path) {
            try {
                var r = client.getObjectRetention(q -> q.bucket(bucket).key(key(path))).retention();
                return r == null ? null : r.retainUntilDate();
            } catch (S3Exception e) {
                return null;
            }
        }

        @Override
        public StoreLock storeLock() {
            try {
                var c = client.getObjectLockConfiguration(r -> r.bucket(bucket)).objectLockConfiguration();
                boolean on = c != null && "Enabled".equals(c.objectLockEnabledAsString());
                var rule = on && c.rule() != null ? c.rule().defaultRetention() : null;
                Integer days = rule == null ? null : rule.days() != null ? rule.days() : rule.years() != null ? rule.years() * 365 : null;
                return new StoreLock(on, rule == null ? null : rule.modeAsString(), days, "bucket " + bucket);
            } catch (S3Exception e) {
                return new StoreLock(false, null, null, "bucket " + bucket + ": Object Lock is not on (" + e.awsErrorDetails().errorCode() + ")");
            }
        }

        @Override
        public boolean exists(String path) {
            try {
                client.headObject(HeadObjectRequest.builder().bucket(bucket).key(key(path)).build());
                return true;
            } catch (NoSuchKeyException e) {
                return false;
            } catch (S3Exception e) {
                if (e.statusCode() == 404) {
                    return false;
                }
                throw new LakeEditionException("cannot reach " + path + ": " + e.getMessage(), e);
            }
        }

        @Override
        public byte[] read(String path) throws IOException {
            try {
                return client.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key(path)).build()).asByteArray();
            } catch (S3Exception e) {
                throw new IOException(e.getMessage(), e);
            }
        }

        @Override
        public String relative(String given) {
            for (String s : List.of(scheme, "s3", "s3a", "s3n")) {
                String head = s + "://" + bucket + "/" + prefix;
                if (given.startsWith(head)) {
                    return given.substring(head.length());
                }
            }
            return given.contains("://") || given.startsWith("/") ? null : given;
        }

        @Override
        public void close() {
            client.close();
        }
    }
}
