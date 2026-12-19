package io.github.lunasaw.voglander.service.live;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;

/** Reads only box headers and the movie header of finalized, non-fragmented ZLM recordings. */
final class Mp4ArchiveDuration {
    private static final int MOOV = 0x6d6f6f76;
    private static final int MVHD = 0x6d766864;

    private Mp4ArchiveDuration() {}

    static Duration read(Path path) throws IOException {
        try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
            return read(channel);
        }
    }

    static Duration read(FileChannel channel) throws IOException {
        Box movie = find(channel, 0, channel.size(), MOOV);
        Box header = find(channel, movie.body(), movie.end(), MVHD);
        int version = Byte.toUnsignedInt(read(channel, header.body(), 1).get());
        int fieldOffset = version == 0 ? 12 : 20;
        int fieldSize = version == 0 ? 8 : 12;
        if (version > 1 || header.end() - header.body() < fieldOffset + fieldSize) {
            throw new IOException("Invalid MP4 movie header");
        }
        var fields = read(channel, header.body() + fieldOffset, fieldSize);
        long scale = Integer.toUnsignedLong(fields.getInt());
        long ticks = version == 0 ? Integer.toUnsignedLong(fields.getInt()) : fields.getLong();
        if (scale == 0 || ticks <= 0 || (version == 0 && ticks == 0xffffffffL) || ticks / scale > 172800
            || channel.size() < movie.end()) {
            throw new IOException("Invalid MP4 duration");
        }
        return Duration.ofSeconds(ticks / scale, (ticks % scale) * 1_000_000_000L / scale);
    }

    private static Box find(FileChannel channel, long start, long limit, int expected) throws IOException {
        for (int i = 0; i < 4096 && limit - start >= 8; i++) {
            var h = read(channel, start, 8);
            long size = Integer.toUnsignedLong(h.getInt());
            int type = h.getInt();
            long headerSize = 8;
            if (size == 1) {
                if (limit - start < 16) throw new EOFException();
                size = read(channel, start + 8, 8).getLong();
                headerSize = 16;
            } else if (size == 0) {
                size = limit - start;
            }
            if (size < headerSize || size > limit - start) throw new IOException("Invalid MP4 box length");
            if (type == expected) return new Box(start + headerSize, start + size);
            start += size;
        }
        throw new IOException("Missing MP4 movie metadata");
    }

    private static ByteBuffer read(FileChannel channel, long offset, int length) throws IOException {
        var data = ByteBuffer.allocate(length);
        while (data.hasRemaining()) {
            int n = channel.read(data, offset + data.position());
            if (n <= 0) throw new EOFException();
        }
        return data.flip();
    }

    private record Box(long body, long end) {}
}
