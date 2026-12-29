// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.ml.lock;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * {@code models.lock}, read in Java (Sprint 12): the same file the ML worker checks before it loads a model (suci-ml
 * {@code models/models.lock}), so the server and the worker agree on what may run. Its SHA-256 over the file's bytes is the
 * {@code models_lock_sha256} the worker reports and {@code extraction_runs} records.
 *
 * <p><b>Version 2</b> ({@code "lock_version": 2}): every entry has
 * <ul>
 * <li>{@code role}: {@code tier2}, {@code embed} or {@code llm};</li>
 * <li>{@code source}, {@code revision}, {@code licence} and {@code licence_evidence {url, line}};</li>
 * <li>either {@code files}, each with its {@code sha256} and {@code size}, or (a hosted model, {@code llm} or {@code embed} only)
 * {@code runtime {provider, model}} and no files. Nothing hosted runs in Release 2: the form is accepted, not used;</li>
 * <li>{@code card {path, sha256}}: the model card that ships with it, relative to the lock's folder.</li>
 * </ul>
 * {@code kind}, {@code format} and {@code exported_with} are kept as they are (the worker reads {@code kind}).
 *
 * <p><b>Version 1</b> (Release 1's file) is still read, so a node can say what a worker runs while the lock moves to version 2: its entries
 * have no role (it is taken from {@code kind}: a GLiNER model is {@code tier2}, an e5 encoder {@code embed}) and no card, and
 * {@link Entry#card()} is empty. A gate that requires a card refuses such an entry.
 *
 * <p>Anything else is refused with one sentence. Immutable and thread-safe.
 */
public record ModelsLock(int version, String defaultModel, Map<String, Entry> models, String sha256) {

    /** What a model is for. */
    public enum Role {
        TIER2, EMBED, LLM;

        /** The name in the file. */
        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }

        static Role of(String key) {
            for (Role r : values()) {
                if (r.key().equals(key)) {
                    return r;
                }
            }
            return null;
        }
    }

    public record FileHash(String sha256, long size) {
    }

    /** Where a licence was read: the page and the line that says it. */
    public record LicenceEvidence(String url, String line) {
    }

    /** A hosted model: who runs it and under what name. */
    public record Runtime(String provider, String model) {
    }

    /** The model card that ships with the entry: its path, relative to the lock's folder, and its SHA-256. */
    public record Card(String path, String sha256) {
    }

    /**
     * One model. {@code files} is empty for a hosted model, {@code runtime} null for a local one; {@code card} is empty only in a version 1
     * lock.
     */
    public record Entry(String name, Role role, String kind, String source, String revision, String licence, LicenceEvidence licenceEvidence,
            Map<String, FileHash> files, Runtime runtime, Optional<Card> card) {

        public Entry {
            files = Collections.unmodifiableMap(new TreeMap<>(files));
        }

        /** Hosted: run by a provider, with no files here. */
        public boolean hosted() {
            return runtime != null;
        }

        /**
         * The SHA-256 a gate compares with what runs: the ONNX model file's ({@code model.onnx}), else the one GGUF file's; empty for a hosted
         * model, or when neither is there.
         */
        public Optional<String> modelSha256() {
            FileHash onnx = files.get("model.onnx");
            if (onnx != null) {
                return Optional.of(onnx.sha256());
            }
            var gguf = files.entrySet().stream().filter(e -> e.getKey().endsWith(".gguf")).toList();
            return gguf.size() == 1 ? Optional.of(gguf.getFirst().getValue().sha256()) : Optional.empty();
        }

        /**
         * Checks the model's files in {@code modelsDir/<name>/} against the lock, as the worker does before it loads them; throws
         * {@link ModelsLockException} on a missing file or a different hash.
         */
        public void verify(Path modelsDir) {
            if (hosted()) {
                throw new ModelsLockException("The model " + name + " is hosted and has no files to check.");
            }
            Path dir = modelsDir.resolve(name);
            for (Map.Entry<String, FileHash> f : files.entrySet()) {
                Path file = dir.resolve(f.getKey());
                if (!Files.isRegularFile(file)) {
                    throw new ModelsLockException("The file " + f.getKey() + " of the model " + name + " is missing.");
                }
                if (!f.getValue().sha256().equals(sha256(file))) {
                    throw new ModelsLockException("The file " + f.getKey() + " of the model " + name + " does not match models.lock.");
                }
            }
        }
    }

    /** One sentence, as every refusal of the lock. */
    public static final class ModelsLockException extends IllegalArgumentException {
        public ModelsLockException(String message) {
            super(message);
        }
    }

    private static final Pattern HEX64 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]*$");
    private static final ObjectMapper JSON = JsonMapper.builder().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    public ModelsLock {
        models = Collections.unmodifiableMap(new LinkedHashMap<>(models));
    }

    /** The entry named {@code name}, if the lock has it. */
    public Optional<Entry> entry(String name) {
        return Optional.ofNullable(models.get(name));
    }

    /** The lock's default entry (the one a worker runs when none is named), if it names one. */
    public Optional<Entry> defaultEntry() {
        return defaultModel == null ? Optional.empty() : entry(defaultModel);
    }

    /** Reads {@code models.lock} from a file. */
    public static ModelsLock read(Path file) {
        try {
            return parse(Files.readAllBytes(file));
        } catch (IOException e) {
            throw new ModelsLockException("models.lock cannot be read: " + file.getFileName() + ".");
        }
    }

    /** Reads {@code models.lock} from its bytes. */
    public static ModelsLock parse(byte[] bytes) {
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (IOException e) {
            throw new ModelsLockException("models.lock is not valid JSON.");
        }
        if (root == null || !root.isObject()) {
            throw new ModelsLockException("models.lock is not a JSON object.");
        }
        JsonNode v = root.get("lock_version");
        if (v == null || !v.isInt() || (v.intValue() != 1 && v.intValue() != 2)) {
            throw new ModelsLockException("models.lock has no lock_version this server reads (1 or 2).");
        }
        int version = v.intValue();
        JsonNode models = root.get("models");
        if (models == null || !models.isObject() || models.isEmpty()) {
            throw new ModelsLockException("models.lock lists no models.");
        }
        Map<String, Entry> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> e : models.properties()) {
            out.put(e.getKey(), entry(version, e.getKey(), e.getValue()));
        }
        String dflt = text(root, "default", false, "models.lock");
        if (dflt != null && !out.containsKey(dflt)) {
            throw new ModelsLockException("models.lock names a default model it does not list: " + dflt + ".");
        }
        return new ModelsLock(version, dflt, out, sha256(bytes));
    }

    private static Entry entry(int version, String name, JsonNode n) {
        if (!NAME.matcher(name).matches()) {
            throw new ModelsLockException("models.lock has a model name that is not a plain folder name: " + name + ".");
        }
        String where = "the model " + name;
        if (!n.isObject()) {
            throw new ModelsLockException("In models.lock, " + where + " is not an object.");
        }
        String kind = text(n, "kind", version == 1, where);
        Role role;
        if (version == 1) {
            role = kind.startsWith("gliner") ? Role.TIER2 : kind.startsWith("e5") ? Role.EMBED : null;
            if (role == null) {
                throw new ModelsLockException("In models.lock, " + where + " has a kind whose role is unknown: " + kind + ".");
            }
        } else {
            String r = text(n, "role", true, where);
            role = Role.of(r);
            if (role == null) {
                throw new ModelsLockException("In models.lock, " + where + " has a role other than tier2, embed or llm: " + r + ".");
            }
        }
        String source = text(n, "source", true, where);
        String revision = text(n, "revision", true, where);
        String licence = text(n, "licence", true, where);
        JsonNode ev = n.get("licence_evidence");
        if (ev == null || !ev.isObject()) {
            throw new ModelsLockException("In models.lock, " + where + " has no licence_evidence.");
        }
        LicenceEvidence evidence = new LicenceEvidence(text(ev, "url", true, where + "'s licence_evidence"), text(ev, "line", true,
                where + "'s licence_evidence"));
        JsonNode filesNode = n.get("files");
        JsonNode runtimeNode = n.get("runtime");
        Map<String, FileHash> files = new TreeMap<>();
        Runtime runtime = null;
        if (runtimeNode != null && version == 2) {
            if (filesNode != null && !(filesNode.isObject() && filesNode.isEmpty())) {
                throw new ModelsLockException("In models.lock, " + where + " has both files and a runtime.");
            }
            if (role == Role.TIER2) {
                throw new ModelsLockException("In models.lock, " + where + " is a Tier 2 model and cannot be hosted.");
            }
            if (!runtimeNode.isObject()) {
                throw new ModelsLockException("In models.lock, " + where + " has a runtime that is not an object.");
            }
            runtime = new Runtime(text(runtimeNode, "provider", true, where + "'s runtime"), text(runtimeNode, "model", true, where + "'s runtime"));
        } else {
            if (filesNode == null || !filesNode.isObject() || filesNode.isEmpty()) {
                throw new ModelsLockException("In models.lock, " + where + " lists no files.");
            }
            for (Map.Entry<String, JsonNode> f : filesNode.properties()) {
                if (!NAME.matcher(f.getKey()).matches() || f.getKey().contains("..")) {
                    throw new ModelsLockException("In models.lock, " + where + " has a file name that is not a plain name: " + f.getKey() + ".");
                }
                String sha = text(f.getValue(), "sha256", true, where + "'s file " + f.getKey());
                JsonNode size = f.getValue().get("size");
                if (!HEX64.matcher(sha).matches() || size == null || !size.canConvertToLong() || size.longValue() < 0) {
                    throw new ModelsLockException("In models.lock, " + where + "'s file " + f.getKey() + " needs a lower-case SHA-256 and a size.");
                }
                files.put(f.getKey(), new FileHash(sha, size.longValue()));
            }
        }
        Optional<Card> card = Optional.empty();
        if (version == 2) {
            JsonNode c = n.get("card");
            if (c == null || !c.isObject()) {
                throw new ModelsLockException("In models.lock, " + where + " has no model card.");
            }
            String path = text(c, "path", true, where + "'s card");
            String sha = text(c, "sha256", true, where + "'s card");
            if (path.startsWith("/") || path.contains("\\") || path.contains(":") || java.util.Arrays.asList(path.split("/")).contains("..")) {
                throw new ModelsLockException("In models.lock, " + where + "'s card path must be relative, with forward slashes: " + path + ".");
            }
            if (!HEX64.matcher(sha).matches()) {
                throw new ModelsLockException("In models.lock, " + where + "'s card needs a lower-case SHA-256.");
            }
            card = Optional.of(new Card(path, sha));
        }
        return new Entry(name, role, kind, source, revision, licence, evidence, files, runtime, card);
    }

    private static String text(JsonNode n, String field, boolean required, String where) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            if (required) {
                throw new ModelsLockException("In models.lock, " + where + " has no " + field + ".");
            }
            return null;
        }
        if (!v.isTextual() || (required && v.textValue().isBlank())) {
            throw new ModelsLockException("In models.lock, " + where + " has a " + field + " that is not text.");
        }
        return v.textValue();
    }

    static String sha256(byte[] bytes) {
        return HexFormat.of().formatHex(digest().digest(bytes));
    }

    static String sha256(Path file) {
        MessageDigest md = digest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            for (int r = in.read(buf); r >= 0; r = in.read(buf)) {
                md.update(buf, 0, r);
            }
        } catch (IOException e) {
            throw new ModelsLockException("The file " + file.getFileName() + " cannot be read.");
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
