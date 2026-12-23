package freshindex;

import java.io.Closeable;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

/** The directory that holds all files. Tests replace it with one that loses power. */
interface Storage extends Closeable {
    List<String> list() throws IOException;

    /** Opens or creates a log. A new file's name is on stable storage when this returns. */
    LogFile openLog(String name) throws IOException;

    /** Returns only once the content and the name are on stable storage. */
    void write(String name, byte[] content) throws IOException;

    Mapped map(String name) throws IOException;

    /** May be undone by a power loss, so the caller must be able to recognise leftover files. */
    void delete(String name) throws IOException;

    record Mapped(MemorySegment data, Runnable unmap) {}

    /** Opens a directory and locks it: two processes writing to it would destroy the data. */
    static Storage open(Path directory) throws IOException {
        Files.createDirectories(directory);
        // The system frees the lock when the process dies.
        FileChannel lock = FileChannel.open(directory.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        boolean locked = false;
        try {
            locked = lock.tryLock() != null;
        } catch (OverlappingFileLockException e) {
            // held by this process
        }
        if (!locked) {
            lock.close();
            throw new IOException(directory + " is in use by another process");
        }
        return new Storage() {
            @Override public List<String> list() throws IOException {
                try (var files = Files.list(directory)) {
                    return files.map(f -> f.getFileName().toString()).filter(f -> !f.equals("lock")).sorted().toList();
                }
            }

            @Override public LogFile openLog(String name) throws IOException {
                return LogFile.open(directory.resolve(name));
            }

            @Override public void write(String name, byte[] content) throws IOException {
                try (FileChannel file = FileChannel.open(directory.resolve(name), StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    for (ByteBuffer left = ByteBuffer.wrap(content); left.hasRemaining(); ) file.write(left);
                    file.force(true);
                }
                LogFile.forceDirectory(directory);
            }

            @Override public Mapped map(String name) throws IOException {
                Arena arena = Arena.ofShared();
                try (FileChannel file = FileChannel.open(directory.resolve(name), StandardOpenOption.READ)) {
                    return new Mapped(file.map(FileChannel.MapMode.READ_ONLY, 0, file.size(), arena), arena::close);
                } catch (IOException | RuntimeException e) {
                    arena.close();
                    throw e;
                }
            }

            @Override public void delete(String name) throws IOException {
                Files.deleteIfExists(directory.resolve(name));
            }

            @Override public void close() throws IOException {
                lock.close();
            }
        };
    }
}
