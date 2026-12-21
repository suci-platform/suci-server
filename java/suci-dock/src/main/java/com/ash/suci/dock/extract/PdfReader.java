// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.dock.extract;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.apache.fontbox.FontBoxFont;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.CIDFontMapping;
import org.apache.pdfbox.pdmodel.font.FontMapper;
import org.apache.pdfbox.pdmodel.font.FontMappers;
import org.apache.pdfbox.pdmodel.font.FontMapping;
import org.apache.pdfbox.pdmodel.font.PDCIDSystemInfo;
import org.apache.pdfbox.pdmodel.font.PDFontDescriptor;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * The process {@link PdfText} starts for one PDF: the document comes on standard input (its length, then its bytes), the text goes to
 * standard output. It uses nothing of the server but this class. Arguments: the most pages, characters and seconds.
 */
final class PdfReader {

    static final int OUT_OF_MEMORY = 3;                              // what the JVM exits with under -XX:+ExitOnOutOfMemoryError
    static final byte STARTED = 'R', TEXT = 'T', SKIPPED = 'S';
    /**
     * Given for every document, so that one whose password is empty is not opened either: a PDF somebody encrypted is reported, not
     * decrypted.
     */
    private static final String NO_PASSWORD = "\u0001suci opens no encrypted file\u0001";

    private PdfReader() {
    }

    /** A cap was passed; the message is the reason the caller sees. */
    private static final class Over extends IOException {
        private static final long serialVersionUID = 1L;

        Over(String why) {
            super(why, null);
        }
    }

    public static void main(String[] args) throws IOException {
        int maxPages = Integer.parseInt(args[0]), maxChars = Integer.parseInt(args[1]), seconds = Integer.parseInt(args[2]);
        Thread.ofPlatform().daemon().start(() -> {                    // should the server die, this process does not outlive its time
            try {
                Thread.sleep(seconds * 1000L + 1000);
            } catch (InterruptedException e) {
                // then it is over anyway
            }
            Runtime.getRuntime().halt(1);
        });
        OutputStream raw = System.out;
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));         // nothing else may write into the answer
        DataOutputStream out = new DataOutputStream(raw);
        out.writeByte(STARTED);
        out.flush();
        DataInputStream in = new DataInputStream(System.in);
        byte[] pdf = new byte[in.readInt()];
        in.readFully(pdf);
        String skipped;
        try {
            Stripper s = text(pdf, maxPages, maxChars);
            String clean = clean(s.written.toString());
            if (!clean.isBlank()) {
                byte[] text = clean.getBytes(StandardCharsets.UTF_8);
                out.writeByte(TEXT);
                out.writeInt(s.blank);
                out.writeInt(s.ends.size());
                for (int end : s.ends) {
                    out.writeInt(end);
                }
                out.write(text);
                out.flush();
                return;
            }
            skipped = PdfText.NO_TEXT;
        } catch (Over e) {
            skipped = e.getMessage();
        } catch (StackOverflowError e) {
            skipped = PdfText.TOO_DEEP;
        } catch (IOException | RuntimeException | LinkageError e) {
            // a password that does not fit, or a kind of encryption PDFBox needs another library for: both come from this package
            skipped = fromEncryption(e) ? PdfText.ENCRYPTED : PdfText.MALFORMED;
        }
        out.writeByte(SKIPPED);
        out.write(skipped.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static boolean fromEncryption(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            for (StackTraceElement at : t.getStackTrace()) {
                if (at.getClassName().startsWith("org.apache.pdfbox.pdmodel.encryption.")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Stripper text(byte[] pdf, int maxPages, int maxChars) throws IOException {
        FontMappers.set(new OneFont());
        try (PDDocument d = Loader.loadPDF(pdf, NO_PASSWORD, null, null, IOUtils.createMemoryOnlyStreamCache())) {
            if (d.isEncrypted()) {
                throw new Over(PdfText.ENCRYPTED);
            }
            if (d.getNumberOfPages() > maxPages) {
                throw new Over("the PDF has more than " + maxPages + " pages");
            }
            Stripper s = new Stripper(maxPages, maxChars);
            s.writeText(d, s.out);
            s.finish(d.getNumberOfPages());
            return s;
        }
    }

    /**
     * What PostgreSQL and UTF-8 cannot hold is replaced, one character for one, so page ends stay right: a font's own table says what
     * its glyphs mean, and it can say NUL or half a surrogate pair.
     */
    static String clean(String text) {
        StringBuilder b = new StringBuilder(text);
        for (int i = 0; i < b.length(); i++) {
            char c = b.charAt(i);
            if (Character.isISOControl(c) && c != '\n' && c != '\t') {
                b.setCharAt(i, ' ');
            } else if (Character.isHighSurrogate(c) && i + 1 < b.length() && Character.isLowSurrogate(b.charAt(i + 1))) {
                i++;
            } else if (Character.isSurrogate(c)) {
                b.setCharAt(i, '\uFFFD');
            }
        }
        return b.toString();
    }

    /** PDFBox's text in reading order, every setting that shapes it given here rather than left to a default. */
    private static final class Stripper extends PDFTextStripper {

        final StringBuilder written = new StringBuilder();
        final Writer out;
        final List<Integer> ends = new ArrayList<>();
        final int maxPages;
        int blank;

        Stripper(int maxPages, int maxChars) {
            this.maxPages = maxPages;
            this.out = new Writer() {
                @Override
                public void write(char[] c, int off, int len) throws IOException {
                    if (written.length() + len > maxChars) {
                        throw new Over("the PDF has more than " + maxChars + " characters of text");
                    }
                    written.append(c, off, len);
                }

                @Override
                public void flush() {
                    // nothing is held back
                }

                @Override
                public void close() {
                    // nothing to close
                }
            };
            setSortByPosition(true);
            setSuppressDuplicateOverlappingText(false);
            setShouldSeparateByBeads(false);
            setAddMoreFormatting(false);
            setSpacingTolerance(0.5f);
            setAverageCharTolerance(0.3f);
            setWordSeparator(" ");
            setLineSeparator("\n");
            setParagraphStart("");
            setParagraphEnd("");
            setArticleStart("");
            setArticleEnd("");
            setPageStart("");
            setPageEnd("\n\n");                                       // a blank line, so a page's first line never joins the last one's paragraph
        }

        @Override
        public void processPage(PDPage page) throws IOException {
            if (getCurrentPageNo() > maxPages) {                      // the count a file declares need not be the pages it has
                throw new Over("the PDF has more than " + maxPages + " pages");
            }
            finish(getCurrentPageNo() - 1);
            int from = written.length();
            super.processPage(page);
            if (written.substring(from).isBlank()) {
                written.setLength(from);
                blank++;
            }
            ends.add(written.length());
        }

        /** Pages with no content at all are not visited: they end where the one before them does. */
        void finish(int pages) {
            while (ends.size() < pages) {
                ends.add(written.length());
                blank++;
            }
        }
    }

    /**
     * One font for every font a PDF names but does not hold: Liberation Sans, from PDFBox's own jar. PDFBox would look among the
     * machine's fonts, whose widths decide where words end, and keep a list of them in a file.
     */
    private static final class OneFont implements FontMapper {

        private final TrueTypeFont font;

        OneFont() throws IOException {
            try (InputStream in = PDDocument.class.getResourceAsStream("/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf")) {
                font = new TTFParser().parse(new RandomAccessReadBuffer(in));
            }
        }

        @Override
        public FontMapping<TrueTypeFont> getTrueTypeFont(String name, PDFontDescriptor d) {
            return new FontMapping<>(font, true);
        }

        @Override
        public FontMapping<FontBoxFont> getFontBoxFont(String name, PDFontDescriptor d) {
            return new FontMapping<>(font, true);
        }

        @Override
        public CIDFontMapping getCIDFont(String name, PDFontDescriptor d, PDCIDSystemInfo info) {
            return new CIDFontMapping(null, font, true);
        }
    }
}
