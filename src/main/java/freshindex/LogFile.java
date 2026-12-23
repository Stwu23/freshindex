package freshindex;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** The few file operations the log needs. Tests replace it with a disk that loses power. */
interface LogFile extends Closeable {
    long size() throws IOException;

    /** Fills the buffer from the given position, or throws if the file is too short. */
    void read(ByteBuffer into, long position) throws IOException;

    void append(ByteBuffer data) throws IOException;

    void truncate(long size) throws IOException;

    /** Returns only once everything written so far is on stable storage. */
    void force() throws IOException;

    static LogFile open(Path path) throws IOException {
        FileChannel channel = FileChannel.open(path,
                StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        // Always, not only on creation: an earlier process may have died before doing it.
        Path directory = path.toAbsolutePath().normalize().getParent();
        forceDirectory(directory);
        if (directory.getParent() != null) forceDirectory(directory.getParent());
        return new LogFile() {
            @Override public long size() throws IOException {
                return channel.size();
            }

            @Override public void read(ByteBuffer into, long position) throws IOException {
                while (into.hasRemaining()) {
                    int n = channel.read(into, position);
                    if (n < 0) throw new IOException("log ended early at " + position);
                    position += n;
                }
            }

            @Override public void append(ByteBuffer data) throws IOException {
                long position = channel.size();
                while (data.hasRemaining()) position += channel.write(data, position);
            }

            @Override public void truncate(long size) throws IOException {
                channel.truncate(size);
            }

            @Override public void force() throws IOException {
                channel.force(false);
            }

            @Override public void close() throws IOException {
                channel.close();
            }
        };
    }

    /** On Linux a new file's name is only durable after its directory is synced. Windows cannot do this. */
    private static void forceDirectory(Path directory) throws IOException {
        if (System.getProperty("os.name").startsWith("Windows")) return;
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
}
