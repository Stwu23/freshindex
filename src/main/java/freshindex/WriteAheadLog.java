package freshindex;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.zip.CRC32C;

/**
 * An append-only log of frames. Each frame is written and synced before the next one starts:
 *
 * <pre>magic (4) | file offset of this frame (8) | payload length (4) | CRC-32C (4) | payload</pre>
 *
 * A crash can only damage the last frame, so an unfinished write is one bad frame at the end. It was
 * never acknowledged and is cut off. If another frame header follows the bad bytes, whether or not
 * that frame is intact, the bad bytes were once synced and the disk damaged them: refuse to start.
 *
 * <p>Not detectable: later damage to the last synced frame alone, damage that also destroys every
 * header after it, and a file that lost whole frames from its end.
 */
final class WriteAheadLog implements Closeable {
    static final int MAGIC = 0x46495831; // "FIX1"
    static final int HEADER = 20;
    static final int MAX_PAYLOAD = 16 << 20;

    interface FrameReader {
        void accept(byte[] payload) throws IOException;
    }

    record Recovery(long frames, long validBytes, long discardedBytes) {}

    private final LogFile file;
    private final Recovery recovery;
    private long end;
    private boolean failed;

    /**
     * Takes ownership of the file, also if this fails. {@code last} is false for a log that was finished
     * before a newer one was started.
     */
    WriteAheadLog(LogFile file, boolean last, FrameReader reader) throws IOException {
        this.file = file;
        try {
            recovery = recover(last, reader);
        } catch (Throwable e) {
            file.close();
            throw e;
        }
    }

    private Recovery recover(boolean last, FrameReader reader) throws IOException {
        long size = file.size();
        long frames = 0;
        for (byte[] payload; (payload = readFrame(end, size)) != null; frames++) {
            reader.accept(payload);
            end += HEADER + payload.length;
        }
        long discarded = size - end;
        if (discarded > 0) {
            if (!last) throw new IOException("log is corrupt at byte " + end + ": it was finished, but its end is unreadable");
            long later = findHeaderAfter(end, size);
            if (later >= 0)
                throw new IOException("log is corrupt at byte " + end + ": another frame follows at " + later);
            if (discarded > HEADER + MAX_PAYLOAD)
                throw new IOException("log is corrupt at byte " + end + ": " + discarded
                        + " unreadable bytes is more than one unfinished write");
            file.truncate(end);
        }
        // A process can die between write and sync. Its last frame is then readable from the system's
        // cache but not yet on disk, so sync before anyone can see it.
        file.force();
        return new Recovery(frames, end, discarded);
    }

    long size() {
        return end;
    }

    Recovery recovery() {
        return recovery;
    }

    /** Returns after the payload is on stable storage. Not thread-safe: one writer owns the log. */
    void append(byte[] payload) throws IOException {
        if (failed) throw new IOException("log failed earlier and must be reopened");
        if (payload.length == 0 || payload.length > MAX_PAYLOAD)
            throw new IllegalArgumentException("bad payload size " + payload.length);
        ByteBuffer frame = ByteBuffer.allocate(HEADER + payload.length);
        frame.putInt(MAGIC).putLong(end).putInt(payload.length).putInt(checksum(end, payload)).put(payload).flip();
        // After a failed sync the kernel may drop the dirty pages and report success next time,
        // so retrying is unsafe.
        failed = true;
        file.append(frame);
        file.force();
        end += HEADER + payload.length;
        failed = false;
    }

    /** The payload of a valid frame at this position, or null. */
    private byte[] readFrame(long position, long size) throws IOException {
        if (size - position < HEADER) return null;
        ByteBuffer header = ByteBuffer.allocate(HEADER);
        file.read(header, position);
        header.flip();
        if (header.getInt() != MAGIC || header.getLong() != position) return null;
        int length = header.getInt();
        int expected = header.getInt();
        if (length <= 0 || length > MAX_PAYLOAD || length > size - position - HEADER) return null;
        byte[] payload = new byte[length];
        file.read(ByteBuffer.wrap(payload), position + HEADER);
        return checksum(position, payload) == expected ? payload : null;
    }

    private long findHeaderAfter(long bad, long size) throws IOException {
        ByteBuffer window = ByteBuffer.allocate(1 << 20);
        for (long start = bad + 1; start + HEADER <= size; start += window.capacity() - 11) {
            window.clear().limit((int) Math.min(window.capacity(), size - start));
            file.read(window, start);
            for (int i = 0; i + 12 <= window.limit(); i++)
                if (window.getInt(i) == MAGIC && window.getLong(i + 4) == start + i) return start + i;
        }
        return -1;
    }

    private static int checksum(long position, byte[] payload) {
        CRC32C crc = new CRC32C();
        crc.update(ByteBuffer.allocate(12).putLong(position).putInt(payload.length).flip());
        crc.update(payload);
        return (int) crc.getValue();
    }

    @Override public void close() throws IOException {
        file.close();
    }
}
