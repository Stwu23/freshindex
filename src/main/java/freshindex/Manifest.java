package freshindex;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Says which files are the index. Each change appends the complete new list to a log, so a crash
 * leaves either the old list or the new one, never a mixture. Files that are not listed are leftovers.
 */
final class Manifest implements Closeable {
    static final String NAME = "manifest";

    /** Everything in logs numbered below {@code firstLog} is contained in the segments. */
    record State(long firstLog, List<String> segments) {}

    private final WriteAheadLog log;
    private State state;

    Manifest(LogFile file) throws IOException {
        log = new WriteAheadLog(file, true, payload -> state = decode(payload));
    }

    /** Null in a new directory. */
    State state() {
        return state;
    }

    void replace(State next) throws IOException {
        log.append(encode(next));
        state = next;
    }

    private static byte[] encode(State s) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        out.writeLong(s.firstLog);
        out.writeInt(s.segments.size());
        for (String name : s.segments) out.writeUTF(name);
        return bytes.toByteArray();
    }

    private static State decode(byte[] payload) throws IOException {
        var in = new DataInputStream(new ByteArrayInputStream(payload));
        long firstLog = in.readLong();
        var names = new ArrayList<String>();
        for (int n = in.readInt(); n > 0; n--) names.add(in.readUTF());
        return new State(firstLog, List.copyOf(names));
    }

    @Override public void close() throws IOException {
        log.close();
    }
}
