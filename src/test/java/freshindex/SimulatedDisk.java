package freshindex;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;

/**
 * A disk that loses power. Killing a process does not test syncing, because the operating system
 * still writes its cache to disk afterwards. Here, bytes that were not synced may be lost, zeroed
 * or scrambled, in any combination of 512-byte sectors.
 */
class SimulatedDisk implements LogFile {
    private static final int SECTOR = 512;
    private final Random random;
    private final boolean syncWorks;
    private byte[] written;
    private byte[] synced;
    private int operationsLeft;

    SimulatedDisk(byte[] content, int operationsUntilPowerLoss, boolean syncWorks, Random random) {
        this.written = content.clone();
        this.synced = content.clone();
        this.operationsLeft = operationsUntilPowerLoss;
        this.syncWorks = syncWorks;
        this.random = random;
    }

    @Override public synchronized long size() {
        return written.length;
    }

    @Override public synchronized void read(ByteBuffer into, long position) throws IOException {
        if (position + into.remaining() > written.length) throw new IOException("read past the end");
        into.put(written, (int) position, into.remaining());
    }

    @Override public synchronized void append(ByteBuffer data) throws IOException {
        int old = written.length;
        int length = data.remaining();
        boolean on = operationsLeft-- > 0;
        if (!on && operationsLeft < -1) throw new IOException("power is off");
        written = Arrays.copyOf(written, old + length);
        data.get(written, old, length);
        if (!on) throw new IOException("power lost during write");
    }

    @Override public synchronized void truncate(long size) throws IOException {
        if (operationsLeft-- <= 0) throw new IOException("power is off");
        written = Arrays.copyOf(written, (int) size);
    }

    @Override public synchronized void force() throws IOException {
        if (operationsLeft-- <= 0) throw new IOException("power lost during sync");
        if (syncWorks) synced = written.clone();
    }

    @Override public void close() {}

    /** The process died but the system did not: unsynced bytes stay readable, and stay unsynced. */
    synchronized void restartProcess(int operationsUntilNextStop) {
        operationsLeft = operationsUntilNextStop;
    }

    /** What is on the disk when the power comes back. */
    synchronized byte[] contentAfterPowerLoss() {
        // Either the synced file, or the written one with damage to sectors that were not yet synced.
        int common = Math.min(synced.length, written.length);
        if (written.length <= synced.length || random.nextInt(4) == 0) return synced.clone();
        byte[] result = Arrays.copyOf(written, common + random.nextInt(written.length - common + 1));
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
