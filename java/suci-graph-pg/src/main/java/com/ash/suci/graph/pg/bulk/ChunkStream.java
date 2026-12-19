// Copyright (c) 2026 Ashutosh Sinha. All rights reserved. Sūci Server. Proprietary: see LICENSE.
package com.ash.suci.graph.pg.bulk;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Byte ranges of an N-Quads file that start and end on a line boundary, so each can be parsed on its own thread: N-Quads is one statement
 * per line. A line that straddles a split point belongs to the range before it.
 */
final class ChunkStream extends InputStream {

    record Range(long start, long end) {
    }

    private final FileChannel ch;
    private long left;
    private final ByteBuffer one = ByteBuffer.allocate(1);

    private ChunkStream(Path file, Range r) throws IOException {
        ch = FileChannel.open(file, StandardOpenOption.READ);
        ch.position(r.start());
        left = r.end() - r.start();
    }

    static InputStream open(Path file, Range r) throws IOException {
        return new ChunkStream(file, r);
    }

    static List<Range> split(Path file, int parts) throws IOException {
        long size = Files.size(file);
        List<Long> starts = new ArrayList<>();
        starts.add(0L);
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer buf = ByteBuffer.allocate(64 * 1024);
            for (int i = 1; i < parts; i++) {
                long pos = Math.max(size * i / parts - 1, starts.getLast());
                long start = size;
                scan:
                while (pos < size) {
                    buf.clear();
                    int got = ch.read(buf, pos);
                    if (got <= 0) {
                        break;
                    }
                    for (int k = 0; k < got; k++) {
                        if (buf.get(k) == '\n') {
                            start = pos + k + 1;
                            break scan;
                        }
                    }
                    pos += got;
                }
                if (start > starts.getLast() && start < size) {
                    starts.add(start);
                }
            }
        }
        List<Range> out = new ArrayList<>();
        for (int i = 0; i < starts.size(); i++) {
            out.add(new Range(starts.get(i), i + 1 < starts.size() ? starts.get(i + 1) : size));
        }
        return out;
    }

    @Override
    public int read() throws IOException {
        one.clear();
        return left <= 0 || ch.read(one) <= 0 ? -1 : (--left >= 0 ? one.get(0) & 0xFF : -1);
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (left <= 0) {
            return -1;
        }
        int got = ch.read(ByteBuffer.wrap(b, off, (int) Math.min(len, left)));
        if (got > 0) {
            left -= got;
        }
        return got;
    }

    @Override
    public void close() throws IOException {
        ch.close();
    }
}
