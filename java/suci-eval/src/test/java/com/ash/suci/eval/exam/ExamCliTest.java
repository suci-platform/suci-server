// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.eval.exam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code suci-eval exam run --local} against a stand-in for llama-server, and {@code verify} on what it wrote. */
class ExamCliTest {

    @Test
    void aLocalTierThreeRunWritesASignedReportThatVerifies(@TempDir Path dir) throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ObjectMapper json = new ObjectMapper();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/chat/completions", ex -> {
            JsonNode req = json.readTree(ex.getRequestBody());
            calls.incrementAndGet();
            assertEquals(0.0, req.path("temperature").asDouble());
            assertEquals("json_schema", req.at("/response_format/type").asText());
            byte[] b = json.writeValueAsBytes(java.util.Map.of("choices", java.util.List.of(java.util.Map.of("message", java.util.Map.of("content", "{\"items\":[]}"))),
                    "usage", java.util.Map.of("prompt_tokens", 100, "completion_tokens", 5)));
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
            ExamCli cli = new ExamCli(new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
            Path reports = dir.resolve("granite");
            int code = cli.run(new String[] {"exam", "run", "--local", "--exam", "t3-quantities", "--llm-url", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                    "--model", "granite-3.3-2b", "--model-sha256", "a".repeat(64), "--limit", "2", "--out", reports.toString(), "--key-file",
                    dir.resolve("k.key").toString()});
            assertEquals(1, code, out + " " + err);                    // a trial is not judged (and found nothing)
            assertEquals(6, calls.get(), "two passages a language");
            assertTrue(out.toString().startsWith("NOT_JUDGED"), out.toString());
            assertTrue(out.toString().contains("A trial over 2 passages a language is not judged"), out.toString());
            JsonNode report = json.readTree(Files.readString(reports.resolve("report.json")));
            assertEquals(2, report.path("limitedPerLanguage").asInt());
            assertEquals("a".repeat(64), report.path("modelSha256").asText());
            assertEquals(0.0, report.at("/scores/recall.fr").asDouble());
            assertTrue(Files.readString(reports.resolve("report.md")).contains("| fr | 2 |"));
            JsonNode line = json.readTree(Files.readAllLines(reports.resolve("answers.jsonl")).getFirst());
            assertEquals("{\"items\":[]}", line.at("/answer/raw").asText(), "the model's text is kept");

            // scored again without the model: the answers are grounded again from their text
            ByteArrayOutputStream rs = new ByteArrayOutputStream();
            assertEquals(1, new ExamCli(new PrintStream(rs, true, StandardCharsets.UTF_8), System.err).run(new String[] {"exam", "rescore", "--answers",
                    reports.resolve("answers.jsonl").toString()}), rs.toString());
            assertEquals(6, calls.get(), "the model is not asked");
            JsonNode re = json.readTree(Files.readString(reports.resolve("rescore").resolve("report.json")));
            assertEquals(6, re.at("/rescoredFrom/regrounded").asInt());
            assertEquals(2, re.path("limitedPerLanguage").asInt());
            assertEquals("a".repeat(64), re.path("modelSha256").asText());
            assertEquals(report.path("scores"), re.path("scores"));

            ByteArrayOutputStream v = new ByteArrayOutputStream();
            int ok = new ExamCli(new PrintStream(v, true, StandardCharsets.UTF_8), System.err).run(new String[] {"exam", "verify", "--report",
                    reports.resolve("report.json").toString(), "--signature", reports.resolve("report.sig.json").toString()});
            assertEquals(0, ok, v.toString());
            Files.writeString(reports.resolve("report.json"), Files.readString(reports.resolve("report.json")).replace("NOT_JUDGED", "PASSED"));
            assertEquals(1, new ExamCli(new PrintStream(new ByteArrayOutputStream()), System.err).run(new String[] {"exam", "verify", "--report",
                    reports.resolve("report.json").toString(), "--signature", reports.resolve("report.sig.json").toString()}));

            ByteArrayOutputStream e2 = new ByteArrayOutputStream();
            assertEquals(2, new ExamCli(new PrintStream(new ByteArrayOutputStream()), new PrintStream(e2, true, StandardCharsets.UTF_8))
                    .run(new String[] {"exam", "run", "--local", "--exam", "t1-rules"}));
            assertEquals("A local run takes a T3_EXTRACT or ANSWER exam; the others run in the server (suci-eval exam run --server).", e2.toString().strip());
        } finally {
            server.stop(0);
        }
    }
}
