// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import com.ash.suci.llm.LlmGateway;
import com.ash.suci.llm.LlmSettings;
import com.ash.suci.llm.provider.OpenAiCompatibleProvider;
import com.ash.suci.trust.sign.SigningKey;
import com.ash.suci.trust.sign.SigningKeyFile;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * {@code suci-eval exam}: the Library Exam from the command line.
 *
 * <pre>
 *   suci-eval exam list
 *   suci-eval exam run --server https://suci.example --token-file ~/.suci/token --exam t1-rules [--card &lt;uuid&gt;] [--out DIR]
 *       over HTTP, as the leakage suite does: starts the server's exam.run job, waits for it and writes report.json, report.md and
 *       report.sig.json (the server's signature) when the caller may read the report
 *   suci-eval exam run --local --exam t3-quantities --llm-url http://127.0.0.1:18431/v1 --model granite-3.3-2b --model-sha256 &lt;hex&gt;
 *       [--key-file FILE] [--out DIR] [--limit N] [--max-tokens 1024] [--exams-dir DIR]
 *       Tier 3 against a local OpenAI-compatible server (llama.cpp's llama-server), signed with a key of this machine (created in the key
 *       file on first use); for choosing the bundled model, not for approving a card, which needs the server's run
 *   suci-eval exam verify --report report.json --signature report.sig.json
 * </pre>
 *
 * Exit status: 0 PASSED (or verified), 1 FAILED, 2 the exam could not run.
 */
public final class ExamCli {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PrintStream out, err;

    ExamCli(PrintStream out, PrintStream err) {
        this.out = out;
        this.err = err;
    }

    public static void main(String[] args) {
        System.exit(new ExamCli(System.out, System.err).run(args));
    }

    int run(String[] args) {
        try {
            int at = args.length > 0 && args[0].equals("exam") ? 1 : 0;
            if (args.length <= at) {
                err.println("Usage: suci-eval exam list | run ... | verify ...");
                return 2;
            }
            Map<String, String> o = options(args, at + 1);
            return switch (args[at]) {
                case "list" -> list(o);
                case "run" -> o.containsKey("local") ? local(o) : remote(o);
                case "verify" -> verify(o);
                default -> {
                    err.println("There is no exam command " + args[at] + ".");
                    yield 2;
                }
            };
        } catch (IllegalArgumentException | IllegalStateException | IOException e) {
            err.println(e.getMessage());
            return 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("The exam was interrupted.");
            return 2;
        } catch (Exception e) {
            err.println("The exam could not run: " + e.getMessage());
            return 2;
        }
    }

    private static Map<String, String> options(String[] args, int from) {
        Map<String, String> o = new HashMap<>();
        for (int i = from; i < args.length; i++) {
            if (!args[i].startsWith("--")) {
                throw new IllegalArgumentException("The argument " + args[i] + " is not an option.");
            }
            String k = args[i].substring(2);
            if (k.equals("local")) {
                o.put(k, "true");
            } else if (i + 1 < args.length) {
                o.put(k, args[++i]);
            } else {
                throw new IllegalArgumentException("The option --" + k + " needs a value.");
            }
        }
        return o;
    }

    private static String need(Map<String, String> o, String k) {
        String v = o.get(k);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("The option --" + k + " is required.");
        }
        return v;
    }

    private static Corpus.Source source(Map<String, String> o) {
        return o.containsKey("exams-dir") ? Corpus.Source.folder(Path.of(o.get("exams-dir"))) : Corpus.Source.classpath();
    }

    private int list(Map<String, String> o) {
        Corpus.Source src = source(o);
        for (String id : Exam.packaged(src)) {
            Exam e = Exam.load(src, id);
            out.println(e.id() + "\t" + e.kind() + "\tv" + e.version() + "\t" + (e.title() == null ? "" : e.title()));
        }
        return 0;
    }

    private int local(Map<String, String> o) throws Exception {
        Corpus.Source src = source(o);
        Exam exam = Exam.load(src, need(o, "exam"));
        if (exam.kind() != ExamKind.T3_EXTRACT) {
            throw new IllegalArgumentException("A local run takes a T3_EXTRACT exam; the others run in the server (suci-eval exam run --server).");
        }
        Corpus corpus = Corpus.open(src, exam.corpusLock());
        corpus.verify();
        int limit = Integer.parseInt(o.getOrDefault("limit", "0"));
        if (limit > 0) {
            exam = limited(exam, limit);
        }
        int maxTokens = Integer.parseInt(o.getOrDefault("max-tokens", "1024"));
        String sha = need(o, "model-sha256");
        LlmSettings.Provider p = new LlmSettings.Provider("exam-local", "openai", LlmGateway.Residency.LOCAL, need(o, "llm-url"), "/chat/completions",
                need(o, "model"), sha, null, "Authorization", true, maxTokens, 1, BigDecimal.ZERO, BigDecimal.ZERO, null);
        Duration timeout = Duration.ofSeconds(Long.parseLong(o.getOrDefault("request-seconds", "300")));
        ProviderTier3 model = ProviderTier3.of(new OpenAiCompatibleProvider(p, Duration.ofSeconds(10), timeout), maxTokens);
        // every answer kept beside the report (answers.jsonl), so a miss can be read item by item; the corpus is fictional
        Map<String, Subjects.Answer> answers = new java.util.concurrent.ConcurrentHashMap<>();
        Subjects.Tier3Reader reader = new Subjects.Tier3Reader() {
            @Override
            public Subjects.Answer read(String passage) {
                Subjects.Answer a = model.read(passage);
                answers.put(passage, a);
                return a;
            }

            @Override
            public String describe() {
                return model.describe();
            }
        };
        Path dir = Path.of(o.getOrDefault("out", "exam-" + exam.id()));
        Files.createDirectories(dir);
        SigningKey key = SigningKeyFile.loadOrCreate(Path.of(o.getOrDefault("key-file", dir.resolve("exam-signing.key").toString())));
        long t0 = System.nanoTime();
        err.println("Library Exam " + exam.id() + ": " + exam.tier3Items().size() + " passages on " + p.model() + "; about 8 s each on CPU.");
        String runId = "local-" + UUID.randomUUID();
        ExamRunner.Outcome r = ExamRunner.tier3(exam, corpus, reader, new ExamRunner.Context(runId, null, null,
                Integer.parseInt(o.getOrDefault("parallel", "1")), s -> err.println("  " + s + " (" + (System.nanoTime() - t0) / 1_000_000_000 + " s)")));
        r.body().put("modelSha256", sha);
        if (limit > 0) {
            r.body().put("limitedPerLanguage", limit);          // a trial: fewer passages than the exam has
        }
        ExamReport report = ExamReport.of(r.body());
        ExamReport.Signed s = report.sign(key);
        write(dir, report, ExamReport.signatureFile(report, s, key.publicKeys()));
        StringBuilder lines = new StringBuilder();
        for (Exam.Tier3Item it : exam.tier3Items()) {
            Subjects.Answer a = answers.get(corpus.text(it.file()));
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", it.id());
            m.put("gold", it.facts());
            m.put("answer", a);
            lines.append(JSON.writeValueAsString(m)).append('\n');
        }
        Files.writeString(dir.resolve("answers.jsonl"), lines, StandardCharsets.UTF_8);
        out.println(r.passed() ? "PASSED" : "FAILED");
        r.failures().forEach(f -> out.println("  " + f));
        out.println("Report: " + dir.resolve("report.md").toAbsolutePath());
        return r.passed() ? 0 : 1;
    }

    private static Exam limited(Exam e, int perLanguage) {
        Map<String, Integer> seen = new HashMap<>();
        var items = e.tier3Items().stream().filter(i -> seen.merge(i.lang(), 1, Integer::sum) <= perLanguage).toList();
        return new Exam(e.id(), e.version(), e.kind(), e.title(), e.corpusLock(), e.labels(), e.k(), e.thresholds(), e.spanItems(), items, e.searchItems(),
                e.sha256());
    }

    private int remote(Map<String, String> o) throws Exception {
        URI base = URI.create(need(o, "server").replaceAll("/+$", ""));
        String token = Files.readString(Path.of(need(o, "token-file")), StandardCharsets.UTF_8).strip();
        String exam = need(o, "exam");
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        Map<String, Object> body = new HashMap<>();
        if (o.containsKey("card")) {
            body.put("cardId", o.get("card"));
        }
        HttpResponse<String> started = http.send(HttpRequest.newBuilder(base.resolve("/api/v1/exams/" + exam + "/runs")).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
        if (started.statusCode() != 202) {
            throw new IllegalStateException("The server refused the run: " + message(started));
        }
        String run = JSON.readTree(started.body()).path("runId").asText();
        err.println("Library Exam " + exam + ": run " + run + " queued.");
        long until = System.nanoTime() + Duration.ofMinutes(Long.parseLong(o.getOrDefault("wait-minutes", "120"))).toNanos();
        JsonNode state;
        while (true) {
            HttpResponse<String> s = http.send(HttpRequest.newBuilder(base.resolve("/api/v1/exams/runs/" + run)).header("Authorization", "Bearer " + token).GET()
                    .build(), HttpResponse.BodyHandlers.ofString());
            if (s.statusCode() != 200) {
                throw new IllegalStateException("The run cannot be read: " + message(s));
            }
            state = JSON.readTree(s.body());
            String st = state.path("state").asText();
            if (st.equals("PASSED") || st.equals("FAILED") || st.equals("ERROR")) {
                break;
            }
            if (System.nanoTime() > until) {
                throw new IllegalStateException("The run " + run + " did not finish in time; it goes on in the server.");
            }
            Thread.sleep(2000);
        }
        String st = state.path("state").asText();
        if (st.equals("ERROR")) {
            out.println("ERROR");
            out.println("  " + state.path("error").asText());
            return 2;
        }
        HttpResponse<String> rep = http.send(HttpRequest.newBuilder(base.resolve("/api/v1/exams/runs/" + run + "/report")).header("Authorization", "Bearer " + token)
                .GET().build(), HttpResponse.BodyHandlers.ofString());
        out.println(st);
        if (rep.statusCode() == 200) {
            JsonNode r = JSON.readTree(rep.body());
            Path dir = Path.of(o.getOrDefault("out", "exam-" + exam));
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("report.json"), r.path("report").asText(), StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("report.md"), r.path("markdown").asText(), StandardCharsets.UTF_8);
            Map<String, Object> sig = new java.util.TreeMap<>();
            sig.put("purpose", ExamReport.PURPOSE);
            sig.put("reportSha256", r.path("reportSha256").asText());
            sig.put("keyId", r.path("signingKeyId").asText());
            sig.put("signature", r.path("signature").asText());
            sig.put("mlDsaPublic", r.path("mlDsaPublic").asText());
            sig.put("ed25519Public", r.path("ed25519Public").asText());
            Files.writeString(dir.resolve("report.sig.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(sig), StandardCharsets.UTF_8);
            out.println("Report: " + dir.resolve("report.md").toAbsolutePath());
        } else {
            out.println("  The report is shown only to a caller who may read the whole exam Library.");
        }
        return st.equals("PASSED") ? 0 : 1;
    }

    private int verify(Map<String, String> o) throws IOException {
        String report = Files.readString(Path.of(need(o, "report")), StandardCharsets.UTF_8);
        JsonNode sig = JSON.readTree(Files.readString(Path.of(need(o, "signature")), StandardCharsets.UTF_8));
        Base64.Decoder b64 = Base64.getDecoder();
        SigningKey.PublicKeys keys = new SigningKey.PublicKeys(sig.path("keyId").asText(), b64.decode(sig.path("mlDsaPublic").asText()),
                b64.decode(sig.path("ed25519Public").asText()));
        boolean idOk = SigningKey.keyIdOf(keys.mlDsa(), keys.ed25519()).equals(keys.keyId());
        boolean ok = idOk && ExamReport.verify(keys, report, b64.decode(sig.path("signature").asText()));
        out.println(ok ? "VERIFIED by " + keys.keyId() : "NOT VERIFIED: the signature does not match the report and the key.");
        return ok ? 0 : 1;
    }

    private static void write(Path dir, ExamReport r, Map<String, Object> sig) throws IOException {
        Files.writeString(dir.resolve("report.json"), r.canonical(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("report.md"), r.markdown(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("report.sig.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(sig), StandardCharsets.UTF_8);
    }

    private static String message(HttpResponse<String> r) {
        try {
            JsonNode n = JSON.readTree(r.body());
            String m = n.path("message").asText(n.path("error").asText(""));
            return m.isBlank() ? "HTTP " + r.statusCode() + "." : m;
        } catch (IOException e) {
            return "HTTP " + r.statusCode() + ".";
        }
    }
}
