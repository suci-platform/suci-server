// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ash.suci.dock.extract.DocumentText.Read;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.zip.DeflaterOutputStream;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;

/**
 * The PDF text reader on the corpus that suci-testdata generates (tools/generate_pdfs.py; copied here with its golden.json): each text, page
 * place and skip reason is the recorded one, on every machine and run; and on files made to exhaust or confuse it, which are skipped.
 */
class PdfTextTest {

    static final String PDF = "application/pdf";
    final DocumentText texts = new DocumentText(new PdfText(PdfText.Settings.DEFAULT));

    static byte[] file(String name) throws IOException {
        try (InputStream in = PdfTextTest.class.getResourceAsStream("/pdf/" + name)) {
            return in.readAllBytes();
        }
    }

    static DocumentText with(int pages, int chars, int heap, int seconds, String... options) {
        return new DocumentText(new PdfText(new PdfText.Settings(pages, chars, heap, seconds, 2, List.of(options))));
    }

    static String sha256(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void everyFileGivesItsGoldenTextTwice() throws Exception {
        JsonNode golden = new ObjectMapper().readTree(file("golden.json"));
        assertEquals(PdfText.EXTRACTOR, golden.get("extractor").asText(), "a new reader needs new golden texts, and a reason");
        List<String> wrong = new ArrayList<>();
        for (var e : golden.get("files").properties()) {
            Read a = texts.read(file(e.getKey()), PDF), b = texts.read(file(e.getKey()), "Application/PDF; x=y");
            assertEquals(a, b, e.getKey());
            String got = a.isSkipped() ? "{\"skipped\":\"" + a.skipped() + "\"}"
                    : "{\"sha256\":\"" + sha256(a.text()) + "\",\"pageEnds\":" + a.pageEnds().toString().replace(" ", "") + ",\"blankPages\":" + a.blankPages() + "}";
            if (!got.equals(e.getValue().toString())) {
                wrong.add(e.getKey() + ": " + got + "\n" + a.text());
            }
        }
        assertEquals("", String.join("\n", wrong));
        assertEquals(9, golden.get("files").size());
    }

    @Test
    void theTextIsWhatThePageSays() throws Exception {
        Read policy = texts.read(file("policy.pdf"), PDF);
        assertTrue(policy.text().contains("The CET1 ratio must be at least 4.5%. Large exposures must not exceed\nEUR 250 million"), policy.text());
        assertEquals(2, policy.pageEnds().size());
        int second = policy.pageEnds().getFirst();
        assertTrue(policy.text().substring(second).startsWith("Escalation"));
        assertEquals("page=2;char=" + second + "," + policy.text().length(), policy.pages().get(1));
        var found = Tier1.standard(null, null).extract(policy.text()).extracts();
        assertTrue(found.stream().anyMatch(x -> x.label().equals("EUR") && policy.text().substring(x.start(), x.end()).equals("EUR 250 million")), found.toString());

        String scripts = texts.read(file("scripts.pdf"), PDF).text();
        for (String s : List.of("Πολιτική πιστωτικού κινδύνου", "Политика кредитного риска", "信用风险政策", "信用リスク方針", "سياسة المخاطر", "מדיניות סיכונים")) {
            assertTrue(scripts.contains(s), s + " in " + scripts);
        }
        assertTrue(texts.read(file("table.pdf"), PDF).text().contains("Rates 120 64.5\nFX 80 12\n"));
        assertEquals("Only this line is the text of the page.\n\n", texts.read(file("active.pdf"), PDF).text(), "no script, no attachment");
        Read mixed = texts.read(file("mixed.pdf"), PDF);
        assertEquals(1, mixed.blankPages());
        assertEquals(mixed.pageEnds().get(0), mixed.pageEnds().get(1), "the scanned page holds no characters");
        assertEquals("no text layer", texts.read(file("scan.pdf"), PDF).skipped());
        assertEquals("encrypted", texts.read(file("encrypted.pdf"), PDF).skipped(), "though its password is empty");
    }

    @Test
    void theVersionNamedIsTheVersionUsed() {
        assertEquals(PdfText.PDFBOX, org.apache.pdfbox.util.Version.getVersion());
    }

    /** The reader's process lists the classes it loads: none that looks for the machine's fonts. And it leaves no file behind. */
    @Test
    void noInstalledFontIsReadAndNoFileIsLeft() throws Exception {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        var before = names(tmp);
        Path log = Files.createTempFile(tmp, "suci-classes-", ".log");
        try {
            for (String f : List.of("unembedded.pdf", "scripts.pdf", "policy.pdf")) {
                assertNull(with(10, 10_000, 256, 30, "-Xlog:class+load:file=" + log + "::filecount=0").read(file(f), PDF).skipped());
                String loaded = Files.readString(log);
                assertTrue(loaded.contains("PdfReader$OneFont"), "our font mapper is in use");
                assertFalse(loaded.contains("FileSystemFontProvider") || loaded.contains("FontMapperImpl") || loaded.contains("FontFileFinder"),
                        "what looks for installed fonts is not even loaded");
            }
        } finally {
            Files.delete(log);
        }
        assertEquals(before, names(tmp));
    }

    static TreeSet<String> names(Path folder) throws IOException {
        try (var all = Files.list(folder)) {
            return all.map(p -> p.getFileName().toString()).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    // ---------------------------------------------------------------------------------------------------------------------------- hostile

    /** A one-page PDF around the given objects (from 4 on); the page's content is object 4. No cross-reference table: PDFBox rebuilds it. */
    static byte[] pdf(String pages, byte[]... objects) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("%PDF-1.7\n1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n2 0 obj\n" + pages + "\nendobj\n3 0 obj\n<< /Type /Page /Parent 2 0 R "
                + "/MediaBox [0 0 600 800] /Contents 4 0 R /Resources << /Font << /F1 << /Type /Font /Subtype /Type1 /BaseFont /Helvetica >> >> "
                + "/XObject << /X5 5 0 R /X6 6 0 R >> >> >>\nendobj\n").getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < objects.length; i++) {
            out.write((i + 4 + " 0 obj\n").getBytes(StandardCharsets.US_ASCII));
            out.write(objects[i]);
            out.write("\nendobj\n".getBytes(StandardCharsets.US_ASCII));
        }
        out.write("trailer\n<< /Root 1 0 R /Size 20 >>\n%%EOF\n".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    static final String ONE_PAGE = "<< /Type /Pages /Count 1 /Kids [3 0 R] >>";

    static byte[] stream(String dict, byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(("<< /Length " + data.length + " " + dict + " >>\nstream\n").getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.write("\nendstream".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    @Test
    void aFileThatIsNotAPdfOrIsCutShortIsSkipped() throws Exception {
        assertEquals("the PDF cannot be parsed", texts.read(ascii("%PDF-1.7 not text"), PDF).skipped());
        assertEquals("the PDF cannot be parsed", texts.read(new byte[0], PDF).skipped());
        byte[] whole = file("policy.pdf");
        for (int cut : new int[] {20, 300, whole.length / 2, whole.length - 200}) {
            Read r = texts.read(java.util.Arrays.copyOf(whole, cut), PDF);
            assertTrue(r.isSkipped() || !r.text().isBlank(), "an answer either way");
        }
    }

    @Test
    void theCapsSkipWithTheirReason() throws Exception {
        assertEquals("the PDF has more than 1 pages", with(1, 10_000, 256, 30).read(file("policy.pdf"), PDF).skipped());
        assertEquals("the PDF has more than 50 characters of text", with(10, 50, 256, 30).read(file("policy.pdf"), PDF).skipped());
        String kids = "3 0 R ".repeat(20);
        assertTrue(with(10, 10_000, 256, 30).read(pdf("<< /Type /Pages /Count 1 /Kids [" + kids + "] >>", stream("", ascii("BT /F1 9 Tf 9 9 Td (x) Tj ET"))), PDF)
                .skipped().contains("more than 10 pages"), "a page count that lies");
    }

    @Test
    void aDecompressionBombIsSkippedForItsMemory() throws Exception {
        ByteArrayOutputStream z = new ByteArrayOutputStream();
        try (DeflaterOutputStream d = new DeflaterOutputStream(z)) {
            d.write('[');                                             // one list of 200 million numbers
            byte[] numbers = ascii("1 ".repeat(1 << 19));
            for (int i = 0; i < 400; i++) {
                d.write(numbers);
            }
        }
        byte[] bomb = pdf(ONE_PAGE, stream("/Filter /FlateDecode", z.toByteArray()));
        assertTrue(bomb.length < 1_000_000);
        assertEquals("reading the PDF needs more than 64 MB of memory", with(10, 10_000, 64, 30).read(bomb, PDF).skipped());
    }

    @Test
    void formsThatDrawEachOtherWithoutEndAreSkippedForTheirTime() throws Exception {
        String form = "/Type /XObject /Subtype /Form /BBox [0 0 9 9] /Resources << /XObject << /X5 5 0 R /X6 6 0 R >> >>";
        byte[] twice = pdf(ONE_PAGE, stream("", ascii("/X5 Do")), stream(form, ascii("/X6 Do ".repeat(9))), stream(form, ascii("/X5 Do ".repeat(9))));
        long t0 = System.nanoTime();
        Read r = with(10, 10_000, 256, 2).read(twice, PDF);
        assertTrue(r.isSkipped(), r.toString());
        assertTrue(System.nanoTime() - t0 < 10_000_000_000L);
    }

    @Test
    void deepNestingAndHugeCountsAreSkippedOrRead() throws Exception {
        byte[] deep = pdf(ONE_PAGE, stream("/Deep " + "[".repeat(300_000) + "]".repeat(300_000), ascii("BT /F1 9 Tf 9 9 Td (deep) Tj ET")));
        byte[] objects = pdf(ONE_PAGE, stream("", ascii("BT /F1 9 Tf 9 9 Td (many) Tj ET")),
                stream("/Type /ObjStm /N 2147483647 /First 9", ascii("9 0 << >>")));
        byte[] matrix = pdf(ONE_PAGE, stream("/Filter /FlateDecode /DecodeParms << /Predictor 12 /Columns 2147483647 /Colors 32 /BitsPerComponent 16 >>", ascii("x")));
        for (byte[] f : List.of(deep, objects, matrix)) {
            Read r = with(10, 10_000, 128, 10).read(f, PDF);
            assertTrue(r.isSkipped() || r.text().contains("deep") || r.text().contains("many"), r.toString());
        }
        assertFalse(texts.read(file("policy.pdf"), PDF).isSkipped(), "and the node reads the next one");
    }

    @Test
    void whatAPdfSaysThatNoDatabaseCanHoldIsReplaced() {
        assertEquals("a b\n\uFFFDc\uD83D\uDE00", PdfReader.clean("a\u0000b\n\uD800c\uD83D\uDE00"));
    }

    /** The cost of one read, for LIMITS: a text of 100 pages of 45 lines. */
    @Test
    void aHundredPagesAreReadInSeconds() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (PDDocument d = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (int p = 0; p < 100; p++) {
                PDPage page = new PDPage();
                d.addPage(page);
                try (PDPageContentStream c = new PDPageContentStream(d, page)) {
                    c.beginText();
                    c.setFont(font, 10);
                    c.newLineAtOffset(60, 740);
                    for (int i = 0; i < 45; i++) {
                        c.showText("Page " + p + " line " + i + ": exposures to one counterparty must not exceed the limit of the desk.");
                        c.newLineAtOffset(0, -15);
                    }
                    c.endText();
                }
            }
            d.save(out);
        }
        List<Long> millis = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long t0 = System.nanoTime();
            assertEquals(100, texts.read(out.toByteArray(), PDF).pageEnds().size());
            millis.add((System.nanoTime() - t0) / 1_000_000);
        }
        long t0 = System.nanoTime();
        assertFalse(texts.read(file("policy.pdf"), PDF).isSkipped());
        System.out.println("PDF of 100 pages, " + out.size() + " bytes: " + millis + " ms a read; of 2 pages: " + (System.nanoTime() - t0) / 1_000_000 + " ms");
    }

    @Test
    void theReaderGetsNoEnvironmentButWhatAWindowsJvmNeeds() {
        java.util.Map<String, String> env = new java.util.HashMap<>(java.util.Map.of("SystemRoot", "C:\\Windows", "windir", "C:\\Windows",
                "TEMP", "C:\\suci\\tmp", "Tmp", "C:\\suci\\tmp", "SUCI_DB_PASSWORD", "secret", "PATH", "C:\\bin"));
        java.util.Map<String, String> linux = new java.util.HashMap<>(env);
        PdfText.childEnvironment(linux, false);
        assertTrue(linux.isEmpty(), "nothing passes on Linux");
        PdfText.childEnvironment(env, true);
        assertEquals(new TreeSet<>(List.of("SystemRoot", "windir", "TEMP", "Tmp")), new TreeSet<>(env.keySet()));
        assertEquals(PdfText.WINDOWS ? "NUL" : "/dev/null", PdfText.NULL_DEVICE);
    }
}
