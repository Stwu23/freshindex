package freshindex;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;

/**
 * A directory on a disk that loses power. Killing a process does not test syncing, because the
 * operating system still writes its cache to disk afterwards. Here, bytes that were not synced may be
 * lost, zeroed or scrambled, in any combination of 512-byte sectors. New file names can vanish and
 * deleted files can come back until the directory is synced.
 */
class SimulatedStorage implements Storage {
    private static final int SECTOR = 512;

    private static final class Content {
        byte[] written = {};
        byte[] synced = {};
    }

    private final Random random;
    private final boolean syncWorks;
    private final Map<String, Content> names = new HashMap<>();
    private final Map<String, Content> syncedNames = new HashMap<>();
    private int operationsLeft;

    SimulatedStorage(int operationsUntilPowerLoss, boolean syncWorks, Random random) {
        this.operationsLeft = operationsUntilPowerLoss;
        this.syncWorks = syncWorks;
        this.random = random;
    }

    private void step(String action) throws IOException {
        if (operationsLeft-- <= 0) throw new IOException("power lost during " + action);
    }

    /** Runs before every sync of a log. */
    void beforeSync() throws IOException {}

    private void syncDirectory() throws IOException {
        step("directory sync");
        if (!syncWorks) return;
        syncedNames.clear();
        syncedNames.putAll(names);
    }

    private void append(Content c, ByteBuffer data) throws IOException {
        int old = c.written.length;
        int length = data.remaining();
        boolean on = operationsLeft > 0;
        if (operationsLeft-- < 0) throw new IOException("power is off");
        c.written = Arrays.copyOf(c.written, old + length);
        data.get(c.written, old, length);
        if (!on) throw new IOException("power lost during write");
    }

    private void sync(Content c) throws IOException {
        step("sync");
        if (syncWorks) c.synced = c.written.clone();
    }

    @Override public synchronized List<String> list() {
        return names.keySet().stream().sorted().toList();
    }

    @Override public synchronized LogFile openLog(String name) throws IOException {
        if (!names.containsKey(name)) {
            step("create");
            names.put(name, new Content());
        }
        syncDirectory();
        Content c = names.get(name);
        return new LogFile() {
            @Override public long size() {
                synchronized (SimulatedStorage.this) {
                    return c.written.length;
                }
            }

            @Override public void read(ByteBuffer into, long position) throws IOException {
                synchronized (SimulatedStorage.this) {
                    if (position + into.remaining() > c.written.length) throw new IOException("read past the end");
                    into.put(c.written, (int) position, into.remaining());
                }
            }

            @Override public void append(ByteBuffer data) throws IOException {
                synchronized (SimulatedStorage.this) {
                    SimulatedStorage.this.append(c, data);
                }
            }

            @Override public void truncate(long size) throws IOException {
                synchronized (SimulatedStorage.this) {
                    step("truncate");
                    c.written = Arrays.copyOf(c.written, (int) size);
                }
            }

            @Override public void force() throws IOException {
                beforeSync();
                synchronized (SimulatedStorage.this) {
                    sync(c);
                }
            }

            @Override public void close() {}
        };
    }

    @Override public synchronized void write(String name, byte[] content) throws IOException {
        step("create");
        Content c = new Content();
        names.put(name, c);
        append(c, ByteBuffer.wrap(content));
        sync(c);
        syncDirectory();
    }

    @Override public synchronized Mapped map(String name) throws IOException {
        Content c = names.get(name);
        if (c == null) throw new IOException(name + " does not exist");
        return new Mapped(MemorySegment.ofArray(c.written.clone()), () -> {});
    }

    @Override public synchronized void delete(String name) throws IOException {
        step("delete");
        names.remove(name);
    }

    @Override public void close() {}

    /** The process died but the system did not: unsynced bytes stay readable, and stay unsynced. */
    synchronized void restartProcess(int operationsUntilNextStop) {
        operationsLeft = operationsUntilNextStop;
    }

    /** What is on the disk when the power comes back. */
    synchronized SimulatedStorage afterPowerLoss(int operationsUntilNextStop) {
        var next = new SimulatedStorage(operationsUntilNextStop, syncWorks, random);
        var all = new TreeSet<>(names.keySet());
        all.addAll(syncedNames.keySet());
        for (String name : all) {
            Content now = names.get(name), before = syncedNames.get(name);
            Content c = now == before || random.nextBoolean() ? now : before;
            if (c == null) continue;
            var copy = new Content();
            copy.written = damaged(c);
            copy.synced = copy.written.clone();
            next.names.put(name, copy);
            next.syncedNames.put(name, copy);
        }
        return next;
    }

    /** Either the synced content, or the written one with damage to the sectors that were not synced. */
    private byte[] damaged(Content c) {
        int common = c.synced.length;
        if (c.written.length <= common || random.nextInt(4) == 0) return c.synced.clone();
        byte[] result = Arrays.copyOf(c.written, common + random.nextInt(c.written.length - common + 1));
        for (int i = common; i < result.length; ) {
            int end = Math.min(result.length, (i / SECTOR + 1) * SECTOR);
            switch (random.nextInt(3)) {
                case 0 -> Arrays.fill(result, i, end, (byte) 0);
                case 1 -> {
                    byte[] noise = new byte[end - i];
                    random.nextBytes(noise);
                    System.arraycopy(noise, 0, result, i, noise.length);
                }
                default -> { /* this sector reached the disk */ }
            }
            i = end;
        }
        return result;
    }
}
