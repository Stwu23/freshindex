package freshindex;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * One complete version of a product. It is immutable, so a reader sees either all of a version
 * or none of it. A delete is also a version: it must be remembered, or a late update with an
 * older version would bring the product back.
 */
public record Change(String id, long version, boolean deleted, String title, long priceCents, int stock) {

    public Change {
        if (id == null || id.isEmpty()) throw new IllegalArgumentException("id is required");
        if (version <= 0) throw new IllegalArgumentException("version must be positive");
        if (title == null) throw new IllegalArgumentException("title is required");
        if (priceCents < 0) throw new IllegalArgumentException("priceCents must not be negative");
        if (stock < 0) throw new IllegalArgumentException("stock must not be negative");
        // An unpaired surrogate becomes "?" in UTF-8, so the value after a restart would differ.
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(id) || !StandardCharsets.UTF_8.newEncoder().canEncode(title))
            throw new IllegalArgumentException("text is not valid Unicode");
    }

    public static Change put(String id, long version, String title, long priceCents, int stock) {
        return new Change(id, version, false, title, priceCents, stock);
    }

    public static Change delete(String id, long version) {
        return new Change(id, version, true, "", 0, 0);
    }

    static byte[] encode(List<Change> changes) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(changes.size());
            for (Change c : changes) {
                writeText(out, c.id);
                out.writeLong(c.version);
                out.writeBoolean(c.deleted);
                writeText(out, c.title);
                out.writeLong(c.priceCents);
                out.writeInt(c.stock);
            }
        } catch (IOException e) {
            throw new AssertionError("in-memory write failed", e);
        }
        return bytes.toByteArray();
    }

    static List<Change> decode(byte[] payload) throws IOException {
        try (var in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int count = in.readInt();
            var changes = new ArrayList<Change>();
            for (int i = 0; i < count; i++)
                changes.add(new Change(readText(in), in.readLong(), in.readBoolean(), readText(in), in.readLong(), in.readInt()));
            if (in.available() > 0) throw new IOException("unexpected bytes after the last change");
            return changes;
        }
    }

    private static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(utf8.length);
        out.write(utf8);
    }

    private static String readText(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > in.available()) throw new IOException("bad text length " + length);
        return new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }
}
